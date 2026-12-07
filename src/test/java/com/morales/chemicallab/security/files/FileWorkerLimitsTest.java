package com.morales.chemicallab.security.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

/** Exercises a stuck or dead child and admission saturation without invoking an untrusted exploit. */
class FileWorkerLimitsTest {
    public static class SleepingWorker {
        public static void main(String[] args) throws Exception { Thread.sleep(60_000); }
    }
    public static class DyingWorker {
        public static void main(String[] args) { System.exit(137); }
    }

    /** Counts real worker launches; {@code gate} holds a launch inside its slot and {@code fake} replaces the worker. */
    static class Probe extends FileValidationService {
        final AtomicInteger launches=new AtomicInteger();
        volatile CountDownLatch gate=new CountDownLatch(0);
        volatile Class<?> fake;
        Probe(int timeout,int wait,int slots) { super(timeout,wait,slots); }
        @Override List<String> workerCommand() throws IOException {
            launches.incrementAndGet();
            try { gate.await(); } catch(InterruptedException ex) { Thread.currentThread().interrupt(); }
            if(fake==null) return super.workerCommand();
            return new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",
                    System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),fake.getName()));
        }
    }

    final ExecutorService executor=Executors.newCachedThreadPool();
    @AfterEach void stop() throws Exception {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        executor.shutdownNow();
        assertThat(executor.awaitTermination(20,TimeUnit.SECONDS)).isTrue();
    }

    @Test void deadlineIsConfigurableKillsStuckWorkerAndReleasesItsSlotWithoutBlamingTheFile() {
        var service=new Probe(10,0,1); service.fake=SleepingWorker.class;
        long started=System.nanoTime();
        assertUnavailable(() -> service.material(file()));
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-started)).isBetween(9L,14L);
        service.fake=null;
        assertThat(service.material(file()).contentType()).isEqualTo("image/png");
    }

    @Test void aDeadWorkerNeverApprovesTheFileAndIsNotReportedAsAnInvalidFile() {
        var service=new Probe(15,0,1); service.fake=DyingWorker.class;
        assertUnavailable(() -> service.material(file()));
        assertUnavailable(() -> service.historical(FileFixtures.png(),null,"captura.png",true));
    }

    @Test void aRefusedFileIsStillRefusedAsInvalid() {
        byte[] truncated=Arrays.copyOf(FileFixtures.png(),FileFixtures.png().length-4);
        assertThatThrownBy(() -> new FileValidationService(30,0,1).historical(truncated,"image/png","captura.png",true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void aBusyServiceRejectsAtOnceInsideATransactionAndWaitsItsTurnOutside() throws Exception {
        var service=new Probe(30,20,1); service.gate=new CountDownLatch(1);
        var first=executor.submit(() -> service.material(file()));
        until(() -> service.launches.get()==1);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        long start=System.nanoTime();
        assertUnavailable(() -> service.material(file()));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)).isLessThan(500);
        TransactionSynchronizationManager.setActualTransactionActive(false);
        var second=executor.submit(() -> service.material(file()));
        Thread.sleep(300);
        assertThat(second.isDone()).isFalse();
        service.gate.countDown();
        assertThat(first.get(40,TimeUnit.SECONDS).contentType()).isEqualTo("image/png");
        assertThat(second.get(40,TimeUnit.SECONDS).contentType()).isEqualTo("image/png");
    }

    @Test void theWaitForATurnIsBounded() throws Exception {
        var service=new Probe(30,1,1); service.gate=new CountDownLatch(1);
        var first=executor.submit(() -> service.material(file()));
        until(() -> service.launches.get()==1);
        long start=System.nanoTime();
        assertUnavailable(() -> service.material(file()));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)).isBetween(900L,3000L);
        service.gate.countDown();
        first.get(40,TimeUnit.SECONDS);
    }

    @Test void aClassOpeningTheSameCaptureSharesTheRunningValidationButNothingIsRemembered() throws Exception {
        var service=new Probe(30,20,1); service.gate=new CountDownLatch(1);
        var all=new ArrayList<Future<ValidatedFile>>();
        for(int i=0;i<=FileValidationService.MAX_WAITING;i++) all.add(executor.submit(() -> capture(service)));
        until(() -> service.launches.get()==1);
        Thread.sleep(500);
        // Every thread allowed to wait is waiting: one more is told to retry instead of taking an HTTP thread.
        assertUnavailable(() -> capture(service));
        service.gate.countDown();
        for(var one:all) assertThat(one.get(40,TimeUnit.SECONDS).contentType()).isEqualTo("image/png");
        assertThat(service.launches).hasValue(1);
        capture(service);
        assertThat(service.launches).hasValue(2);
    }

    @Test void configurationOutsideItsLimitsDoesNotStart() {
        for(int[] bad:new int[][]{{0,0,1},{91,0,1},{15,-1,1},{15,31,1},{15,0,0},{15,0,5}})
            assertThatThrownBy(() -> new FileValidationService(bad[0],bad[1],bad[2])).isInstanceOf(IllegalArgumentException.class);
    }

    static ValidatedFile capture(FileValidationService service) {
        return service.historical(FileFixtures.png(),"image/png","captura.png",true);
    }
    static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
    }
    static void until(BooleanSupplier ready) throws Exception {
        for(int i=0;i<500&&!ready.getAsBoolean();i++) Thread.sleep(10);
        assertThat(ready.getAsBoolean()).isTrue();
    }
    interface BooleanSupplier { boolean getAsBoolean(); }
    MockMultipartFile file() { return new MockMultipartFile("file","valid.png","image/png",FileFixtures.png()); }
}
