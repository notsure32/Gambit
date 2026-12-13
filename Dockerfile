# Gambit backend for Render / any Docker host (free tiers included).
# Build context = gambit/ root. Render sets PORT; server binds it.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY app/src/main/java/com/harry/gambit/Board.java app/src/main/java/com/harry/gambit/Move.java app/src/main/java/com/harry/gambit/Pgn.java ./app/
COPY server/Json.java server/GambitServer.java ./server/
RUN mkdir -p /out && javac -encoding UTF-8 -d /out app/Board.java app/Move.java app/Pgn.java server/Json.java server/GambitServer.java

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /out /app/classes
ENV PORT=8080
ENV GAMBIT_DATA=/tmp/gambit-data.json
EXPOSE 8080
# GAMBIT_SECRET must be set in the host's environment (Render dashboard).
CMD ["java", "-cp", "/app/classes", "gambitserver.GambitServer"]
