FROM eclipse-temurin:17-jdk AS build

WORKDIR /app

COPY . .

RUN chmod +x mvnw
RUN ./mvnw clean package -DskipTests
# JAR extraído (app.jar + lib/): cada validación de archivos abre un proceso Java, y así no relee el JAR anidado.
RUN mv target/chemical-lab-backend-*.jar target/app.jar && java -Djarmode=tools -jar target/app.jar extract --destination target/extracted

FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /app/target/extracted/ ./

EXPOSE 8080

ENV SPRING_PROFILES_ACTIVE=prod

ENTRYPOINT ["java", "-jar", "app.jar"]
