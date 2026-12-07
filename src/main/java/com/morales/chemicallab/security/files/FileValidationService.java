package com.morales.chemicallab.security.files;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Untrusted parsers run outside the API heap, with a killable deadline and a short bounded wait for a turn.
 * A caller that holds a database transaction never waits: queueing there would drain the connection pool.
 */
@Service
public class FileValidationService {
    public static final int MATERIAL_BYTES = 10 * 1024 * 1024;
    public static final int SNAPSHOT_BYTES = 5 * 1024 * 1024;
    /** HTTP threads that may be parked here at once; the rest are told to retry, so the API keeps answering. */
    static final int MAX_WAITING = 12;
    /** The worker exits with this status only after it examined the file and refused it. */
    static final int REJECTED = 2;
    private static final Logger LOG = LoggerFactory.getLogger(FileValidationService.class);
    private static final Map<String, String> TYPES = Map.of(
            "pdf", "application/pdf", "ppt", "application/vnd.ms-powerpoint",
            "pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg");

    private final int timeoutSeconds;
    private final int waitSeconds;
    private final Semaphore slots;
    private final Semaphore waiting = new Semaphore(MAX_WAITING);
    private final ConcurrentMap<String, CompletableFuture<ValidatedFile>> running = new ConcurrentHashMap<>();

    public FileValidationService() { this(15, 10, 2); }

    @Autowired
    public FileValidationService(@Value("${app.file-validation.timeout-seconds:15}") int timeoutSeconds,
                                 @Value("${app.file-validation.wait-seconds:10}") int waitSeconds,
                                 @Value("${app.file-validation.slots:2}") int slots) {
        if (timeoutSeconds < 1 || timeoutSeconds > 90 || waitSeconds < 0 || waitSeconds > 30 || slots < 1 || slots > 4)
            throw new IllegalArgumentException("app.file-validation: timeout-seconds 1-90, wait-seconds 0-30, slots 1-4");
        this.timeoutSeconds = timeoutSeconds;
        this.waitSeconds = waitSeconds;
        this.slots = new Semaphore(slots, true);
    }

    public ValidatedFile material(MultipartFile file) { return upload(file, MATERIAL_BYTES, false); }
    public ValidatedFile schoolDocument(MultipartFile file) {
        String filename = file == null ? null : file.getOriginalFilename();
        if (filename == null || filename.length() > 180 || !filename.equals(safeName(filename))
                || !filename.toLowerCase(Locale.ROOT).endsWith(".pdf")
                || !"application/pdf".equalsIgnoreCase(file.getContentType())) {
            throw new IllegalArgumentException("Adjunta un PDF con un nombre de archivo válido.");
        }
        return material(file);
    }

    public ValidatedFile snapshot(MultipartFile file) { return upload(file, SNAPSHOT_BYTES, true); }

    private ValidatedFile upload(MultipartFile file, int limit, boolean imageOnly) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException(imageOnly
                ? "Debes adjuntar la captura final de la pizarra (PNG o JPG)." : "Debes adjuntar un archivo.");
        checkLength(file.getSize(), limit);
        String name = safeName(file.getOriginalFilename());
        String type = TYPES.get(extension(name));
        String declared = file.getContentType() == null ? "" : file.getContentType().trim().toLowerCase(Locale.ROOT);
        if (!TYPES.containsValue(declared) || (imageOnly && !declared.startsWith("image/")))
            throw new IllegalArgumentException(imageOnly ? "La captura final debe ser PNG o JPG."
                    : "Tipo de archivo no permitido. Usa PDF, PPT/PPTX o PNG/JPG.");
        if (type == null || !type.equals(declared))
            throw new IllegalArgumentException("La extensión del archivo no coincide con el tipo declarado.");
        try (InputStream input = file.getInputStream()) {
            // Actual bounded read; MultipartFile's client/provider length is not authority.
            byte[] bytes = input.readNBytes(limit + 1);
            checkLength(bytes.length, limit);
            return validate(bytes, type, name, limit);
        } catch (IOException ex) { throw invalid(); }
    }

    /** Historical metadata is only a candidate. Every download revalidates the actual bytes. */
    public ValidatedFile historical(byte[] bytes, String type, String name, boolean imageOnly) {
        int limit = imageOnly ? SNAPSHOT_BYTES : MATERIAL_BYTES;
        if (bytes == null) throw invalid();
        checkLength(bytes.length, limit);
        // Infer the candidate from bytes in the worker, independently of stale metadata/name.
        String candidate = imageOnly ? "image" : "auto";
        return TransactionSynchronizationManager.isActualTransactionActive()
                ? validate(bytes, candidate, safeName(name), limit)
                : shared(bytes, candidate, safeName(name), limit);
    }

    /**
     * A class opening the same capture joins the validation of those exact bytes that is still running. Nothing is
     * remembered afterwards: every download is covered by a validation that finished after it was requested.
     */
    private ValidatedFile shared(byte[] bytes, String candidate, String name, int limit) {
        String key = candidate + ':' + name + ':' + sha256(bytes);
        var mine = new CompletableFuture<ValidatedFile>();
        var current = running.putIfAbsent(key, mine);
        if (current == null) {
            try {
                var result = validate(bytes, candidate, name, limit);
                mine.complete(result);
                return result;
            } catch (RuntimeException | Error failure) {
                mine.completeExceptionally(failure);
                throw failure;
            } finally { running.remove(key, mine); }
        }
        if (!waiting.tryAcquire()) throw busy();
        try { return current.get(waitSeconds + timeoutSeconds + 5L, TimeUnit.SECONDS); }
        catch (TimeoutException ex) { throw busy(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw busy(); }
        catch (ExecutionException ex) {
            if (ex.getCause() instanceof ResponseStatusException) throw busy();
            throw invalid();
        } finally { waiting.release(); }
    }

    private void turn() {
        if (slots.tryAcquire()) return;
        if (waitSeconds == 0 || TransactionSynchronizationManager.isActualTransactionActive() || !waiting.tryAcquire()) throw busy();
        try { if (!slots.tryAcquire(waitSeconds, TimeUnit.SECONDS)) throw busy(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw busy(); }
        finally { waiting.release(); }
    }

    private ValidatedFile validate(byte[] bytes, String candidate, String name, int limit) {
        turn();
        long started = System.nanoTime();
        Path directory = null;
        Process child = null;
        try {
            directory = Files.createTempDirectory("chemicallab-validation-");
            Path input = directory.resolve("input");
            Path output = directory.resolve("output");
            Files.write(input, bytes);
            List<String> command = workerCommand();
            command.addAll(List.of(input.toString(), output.toString(), candidate, Integer.toString(limit)));
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            // Do not pass credentials, application configuration or Java option injection to the worker.
            builder.environment().keySet().removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "PATH")
                    .contains(key.toUpperCase(Locale.ROOT)));
            child = builder.start();
            if (!child.waitFor(timeoutSeconds, TimeUnit.SECONDS)) throw unfinished("timeout", started);
            // Any other status means the process died (memory, start-up), not that the file was examined.
            if (child.exitValue() == REJECTED) throw invalid();
            if (child.exitValue() != 0) throw unfinished("exit " + child.exitValue(), started);
            long size = Files.size(output);
            if (size > limit + 256L || size < 5) throw invalid();
            try (DataInputStream result = new DataInputStream(Files.newInputStream(output))) {
                String detected = result.readUTF();
                if (!TYPES.containsValue(detected)) throw invalid();
                byte[] normalized = result.readNBytes(limit + 1);
                checkLength(normalized.length, limit);
                String ext = switch (detected) {
                    case "image/png" -> "png";
                    case "image/jpeg" -> "jpg";
                    case "application/pdf" -> "pdf";
                    case "application/vnd.ms-powerpoint" -> "ppt";
                    default -> "pptx";
                };
                int dot = name.lastIndexOf('.');
                String stem = dot > 0 ? name.substring(0, dot) : name;
                return new ValidatedFile(normalized, detected, stem + "." + ext);
            }
        } catch (IOException ex) { throw unfinished(ex.getClass().getSimpleName(), started); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw unfinished("interrupted", started); }
        finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                try { child.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
            if (directory != null) {
                // Only our three exact generated paths; archive contents are never extracted.
                for (Path path : List.of(directory.resolve("input"), directory.resolve("output"), directory)) {
                    try { Files.deleteIfExists(path); } catch (IOException ex) { path.toFile().deleteOnExit(); }
                }
            }
            slots.release();
        }
    }

    List<String> workerCommand() throws IOException {
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        var command = new ArrayList<>(List.of(javaExecutable, "-Xmx192m", "-XX:MaxMetaspaceSize=96m", "-Xss512k",
                // A process this short never repays the second compiler or a parallel collector.
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Djava.awt.headless=true"));
        File source = new org.springframework.boot.system.ApplicationHome(FileValidationService.class).getSource();
        if (source != null && source.isFile() && source.getName().endsWith(".jar")) {
            command.addAll(List.of("-jar", source.getAbsolutePath(), "--file-validation-worker"));
        } else {
            command.addAll(List.of("-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    FileValidationWorker.class.getName()));
        }
        return command;
    }

    /** The file was not approved, so it is never delivered or stored; the caller may retry. No user data in the log. */
    private static ResponseStatusException unfinished(String reason, long started) {
        LOG.warn("File validation did not finish: {} after {} ms", reason, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "No se pudo terminar de validar el archivo. Intenta nuevamente en unos segundos.");
    }
    private static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "La validación de archivos está ocupada. Intenta nuevamente.");
    }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    static void checkLength(long length, int limit) {
        if (length <= 0) throw invalid();
        if (length > limit) throw new IllegalArgumentException("El archivo supera el tamaño máximo permitido ("
                + limit / (1024 * 1024) + " MB).");
    }
    public static String safeName(String raw) {
        if (raw == null || raw.isBlank()) return "archivo";
        String name = raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replace("..", "")
                .replaceAll("[^\\p{L}\\p{N} ._()-]", "_").trim();
        if (name.isBlank()) return "archivo";
        return name.length() > 180 ? name.substring(name.length() - 180) : name;
    }
    private static String extension(String name) { return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT); }
    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Archivo inválido o fuera de la política de seguridad. Usa PDF/PPT/PPTX sin cifrado, contenido activo ni objetos incrustados, o PNG/JPG válidos dentro de los límites.");
    }
}
