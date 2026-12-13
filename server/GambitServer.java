package gambitserver;

import com.harry.gambit.Board;
import com.harry.gambit.Move;
import com.harry.gambit.Pgn;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * Gambit internet backend. Dependency-light: JDK com.sun.net.httpserver only,
 * reusing the app's pure-Java Board/Move/Pgn for server-side move validation.
 * Java 8-compatible source style.
 *
 * Auth: HMAC-SHA256 signed tokens (secret from GAMBIT_SECRET).
 * Google login is only enabled when GOOGLE_CLIENT_ID is set, and ID tokens
 * are always verified against Google's tokeninfo endpoint (aud + sub + exp
 * checked). Unverified Google identities are never accepted.
 *
 * Matchmaking colours: in the queue the player who waited longest plays
 * White; in a private challenge the creator plays White. Rematches swap
 * colours. Ratings: default 1200, Elo K=32, applied once per finished game
 * between two distinct users.
 */
public class GambitServer {
    static final String VERSION = "2.3";
    static final long TOKEN_TTL_SECONDS = 30L * 24 * 3600;
    static final long QUEUE_TTL_MS = 10L * 60 * 1000;
    static final long LONG_POLL_MS = 20000;
    static final int MAX_BODY_BYTES = 64 * 1024;

    final Object lock = new Object();
    final Map<String, User> users = new LinkedHashMap<String, User>();
    final Map<String, Game> games = new LinkedHashMap<String, Game>();
    final Map<String, QueueEntry> queue = new LinkedHashMap<String, QueueEntry>();
    final SecureRandom random = new SecureRandom();

    final String secret;
    final boolean secretIsDevDefault;
    final String googleClientId;
    final String googleClientSecret;
    final String googleRedirectUri;
    final File dataFile;

    static class User {
        String id, name, type; // type: guest | google
        int rating = 1200;
    }

    static class Game {
        String id, whiteId, blackId; // blackId null while waiting (challenge)
        String challengeCode;
        Board board = Board.start();
        List<String> moves = new ArrayList<String>();       // UCI
        List<String> sans = new ArrayList<String>();
        List<String> positionKeys = new ArrayList<String>();
        long whiteMs, blackMs, lastMoveAtMs; // lastMoveAtMs 0 until both players present
        String result = "*";                 // * | 1-0 | 0-1 | 1/2-1/2
        String reason;                       // null while ongoing
        String drawOfferBy;                  // user id or null
        long version = 1;
        double timeMinutes;
        int incrementSec;
        String timeControl;
        String rematchGameId;
        Set<String> rematchBy = new LinkedHashSet<String>();
        boolean ratedApplied;
        Integer whiteRatingDelta, blackRatingDelta;
        long createdAtMs;
    }

    static class QueueEntry {
        String queueId, userId, timeControl, gameId;
        double timeMinutes; int incrementSec;
        long createdAtMs; boolean cancelled;
    }

    static class ApiException extends Exception {
        final int status; Map<String, Object> extra;
        ApiException(int status, String msg) { super(msg); this.status = status; }
        ApiException withGame(Map<String, Object> game) {
            extra = new LinkedHashMap<String, Object>(); extra.put("game", game); return this;
        }
    }

    public GambitServer() {
        String s = env("GAMBIT_SECRET");
        secretIsDevDefault = (s == null || s.isEmpty());
        secret = secretIsDevDefault ? "gambit-dev-secret-change-me" : s;
        googleClientId = envOrEmpty("GOOGLE_CLIENT_ID");
        googleClientSecret = envOrEmpty("GOOGLE_CLIENT_SECRET");
        googleRedirectUri = envOrEmpty("GOOGLE_REDIRECT_URI");
        String data = env("GAMBIT_DATA");
        dataFile = new File(data == null || data.isEmpty() ? "server/data.json" : data);
    }

    static String env(String k) { String v = System.getenv(k); return v == null ? null : v.trim(); }
    static String envOrEmpty(String k) { String v = env(k); return v == null ? "" : v; }
    boolean googleConfigured() { return !googleClientId.isEmpty(); }

    public static void main(String[] args) throws Exception {
        GambitServer app = new GambitServer();
        int port = 8080;
        String p = env("PORT");
        if (p != null && !p.isEmpty()) {
            try { port = Integer.parseInt(p); }
            catch (NumberFormatException e) { System.err.println("Invalid PORT '" + p + "', using 8080"); }
        }
        if (app.secretIsDevDefault)
            System.err.println("WARNING: GAMBIT_SECRET is not set; using a development default secret. "
                    + "Set GAMBIT_SECRET to a long random value in production!");
        if (!app.googleConfigured())
            System.err.println("Google login not configured (GOOGLE_CLIENT_ID missing); /auth/google will return 501.");
        app.load();
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", app::dispatch);
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() { synchronized (app.lock) { app.saveLocked(); } }
        }));
        server.start();
        System.out.println("Gambit server v" + VERSION + " listening on port " + port
                + " (data: " + app.dataFile.getPath() + ", googleConfigured=" + app.googleConfigured() + ")");
    }

    // ================= routing =================
    void dispatch(HttpExchange ex) {
        try {
            cors(ex);
            String method = ex.getRequestMethod();
            if ("OPTIONS".equals(method)) { ex.sendResponseHeaders(204, -1); ex.close(); return; }
            String path = ex.getRequestURI().getPath();
            if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

            if ("GET".equals(method) && ("/".equals(path) || "/health".equals(path))) { health(ex); return; }
            if ("POST".equals(method) && "/guest".equals(path)) { guest(ex); return; }
            if ("POST".equals(method) && "/auth/google".equals(path)) { googleIdToken(ex); return; }
            if ("GET".equals(method) && "/auth/google/callback".equals(path)) { googleCallback(ex, query); return; }
            if ("GET".equals(method) && "/me".equals(path)) { me(ex); return; }
            if ("POST".equals(method) && "/queue".equals(path)) { queueJoin(ex); return; }
            if ("POST".equals(method) && "/queue/cancel".equals(path)) { queueCancel(ex); return; }
            if ("GET".equals(method) && path.startsWith("/queue/")) { queuePoll(ex, path.substring(7)); return; }
            if ("POST".equals(method) && "/challenge".equals(path)) { challengeCreate(ex); return; }
            if ("POST".equals(method) && "/challenge/join".equals(path)) { challengeJoin(ex); return; }
            if (path.startsWith("/game/")) {
                String rest = path.substring(6);
                String[] parts = rest.split("/");
                if (parts.length == 1 && "GET".equals(method)) { gameGet(ex, parts[0]); return; }
                if (parts.length == 2 && "GET".equals(method) && "events".equals(parts[1])) { gameEvents(ex, parts[0], query); return; }
                if (parts.length == 2 && "POST".equals(method) && "move".equals(parts[1])) { gameMove(ex, parts[0]); return; }
                if (parts.length == 2 && "POST".equals(method) && "resign".equals(parts[1])) { gameResign(ex, parts[0]); return; }
                if (parts.length == 2 && "POST".equals(method) && "draw".equals(parts[1])) { gameDraw(ex, parts[0]); return; }
                if (parts.length == 2 && "POST".equals(method) && "rematch".equals(parts[1])) { gameRematch(ex, parts[0]); return; }
            }
            throw new ApiException(404, "Not found: " + method + " " + path);
        } catch (ApiException e) {
            sendErrorQuietly(ex, e.status, e.getMessage(), e.extra);
        } catch (Exception e) {
            e.printStackTrace();
            sendErrorQuietly(ex, 500, "Internal server error: " + e.getMessage(), null);
        }
    }

    void health(HttpExchange ex) throws IOException {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.TRUE);
        m.put("version", VERSION);
        m.put("googleConfigured", Boolean.valueOf(googleConfigured()));
        sendJson(ex, 200, m);
    }

    // ================= auth =================
    void guest(HttpExchange ex) throws Exception {
        Map<String, Object> body = readBody(ex);
        String name = cleanName(Json.str(body, "name"), "Guest");
        String guestId = sanitizeId(Json.str(body, "guestId"));
        synchronized (lock) {
            String id = "guest:" + (guestId.isEmpty() ? UUID.randomUUID().toString() : guestId);
            User u = users.get(id);
            if (u == null) { u = new User(); u.id = id; u.type = "guest"; users.put(id, u); }
            u.name = name;
            saveLocked();
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("token", issueToken(u));
            m.put("user", userMap(u));
            sendJson(ex, 200, m);
        }
    }

    void googleIdToken(HttpExchange ex) throws Exception {
        if (!googleConfigured())
            throw new ApiException(501, "Google login not configured on server (GOOGLE_CLIENT_ID missing)");
        Map<String, Object> body = readBody(ex);
        String idToken = Json.str(body, "idToken");
        if (idToken == null || idToken.trim().isEmpty())
            throw new ApiException(400, "Missing idToken");
        Map<String, Object> claims = verifyGoogleIdToken(idToken.trim());
        User u = googleUser(claims);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("token", issueToken(u));
        m.put("user", userMap(u));
        sendJson(ex, 200, m);
    }

    void googleCallback(HttpExchange ex, Map<String, String> query) throws Exception {
        if (googleClientId.isEmpty() || googleClientSecret.isEmpty() || googleRedirectUri.isEmpty())
            throw new ApiException(501, "Google login not configured on server "
                    + "(GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET and GOOGLE_REDIRECT_URI must all be set)");
        String code = query.get("code");
        if (code == null || code.isEmpty()) {
            String err = query.get("error");
            throw new ApiException(400, "Missing authorization code" + (err == null ? "" : " (Google error: " + err + ")"));
        }
        String form = "code=" + URLEncoder.encode(code, "UTF-8")
                + "&client_id=" + URLEncoder.encode(googleClientId, "UTF-8")
                + "&client_secret=" + URLEncoder.encode(googleClientSecret, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(googleRedirectUri, "UTF-8")
                + "&grant_type=authorization_code";
        Map<String, Object> tokenResp = httpJson("POST", "https://oauth2.googleapis.com/token",
                form, "application/x-www-form-urlencoded");
        String idToken = Json.str(tokenResp, "id_token");
        if (idToken == null || idToken.isEmpty()) {
            String desc = Json.str(tokenResp, "error_description");
            String err = Json.str(tokenResp, "error");
            throw new ApiException(502, "Google token exchange failed"
                    + (err == null ? "" : ": " + err) + (desc == null ? "" : " (" + desc + ")"));
        }
        Map<String, Object> claims = verifyGoogleIdToken(idToken);
        User u = googleUser(claims);
        String location = "gambit://auth?token=" + URLEncoder.encode(issueToken(u), "UTF-8");
        ex.getResponseHeaders().set("Location", location);
        byte[] body = ("<html><body>Login complete. <a href=\"" + location + "\">Return to Gambit</a></body></html>")
                .getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(302, body.length);
        OutputStream os = ex.getResponseBody(); os.write(body); os.close();
    }

    /** Verifies an ID token with Google's tokeninfo endpoint. Never trusts unverified claims. */
    Map<String, Object> verifyGoogleIdToken(String idToken) throws Exception {
        String url = "https://oauth2.googleapis.com/tokeninfo?id_token=" + URLEncoder.encode(idToken, "UTF-8");
        Map<String, Object> claims;
        try {
            claims = httpJson("GET", url, null, null);
        } catch (ApiException e) {
            throw new ApiException(401, "Google ID token verification failed: " + e.getMessage());
        }
        String aud = Json.str(claims, "aud");
        if (aud == null || !aud.equals(googleClientId))
            throw new ApiException(401, "Google ID token audience does not match this server's client ID");
        String sub = Json.str(claims, "sub");
        if (sub == null || sub.isEmpty())
            throw new ApiException(401, "Google ID token has no subject (sub)");
        String iss = Json.str(claims, "iss");
        if (iss != null && !iss.equals("accounts.google.com") && !iss.equals("https://accounts.google.com"))
            throw new ApiException(401, "Google ID token issuer is not Google");
        double exp = Json.num(claims, "exp", 0);
        // tokeninfo may return exp as a string
        if (exp == 0) {
            String expStr = Json.str(claims, "exp");
            if (expStr != null) try { exp = Double.parseDouble(expStr); } catch (NumberFormatException ignored) {}
        }
        if (exp > 0 && exp < System.currentTimeMillis() / 1000L)
            throw new ApiException(401, "Google ID token has expired");
        return claims;
    }

    User googleUser(Map<String, Object> claims) {
        String sub = Json.str(claims, "sub");
        String name = Json.str(claims, "name");
        if (name == null || name.trim().isEmpty()) {
            String email = Json.str(claims, "email");
            name = (email != null && email.contains("@")) ? email.substring(0, email.indexOf('@')) : "Player";
        }
        synchronized (lock) {
            String id = "google:" + sub;
            User u = users.get(id);
            if (u == null) { u = new User(); u.id = id; u.type = "google"; users.put(id, u); }
            u.name = cleanName(name, "Player");
            saveLocked();
            return u;
        }
    }

    void me(HttpExchange ex) throws Exception {
        User u = requireAuth(ex);
        synchronized (lock) { sendJson(ex, 200, userMap(u)); }
    }

    String issueToken(User u) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("sub", u.id);
        payload.put("name", u.name);
        payload.put("type", u.type);
        payload.put("exp", Long.valueOf(System.currentTimeMillis() / 1000L + TOKEN_TTL_SECONDS));
        String body = b64url(Json.stringify(payload).getBytes(StandardCharsets.UTF_8));
        return body + "." + b64url(hmac(body));
    }

    User requireAuth(HttpExchange ex) throws ApiException {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ") || h.substring(7).trim().isEmpty())
            throw new ApiException(401, "Missing Authorization: Bearer <token> header");
        String token = h.substring(7).trim();
        int dot = token.lastIndexOf('.');
        if (dot <= 0) throw new ApiException(401, "Malformed token");
        String body = token.substring(0, dot);
        byte[] given;
        try { given = Base64.getUrlDecoder().decode(token.substring(dot + 1)); }
        catch (IllegalArgumentException e) { throw new ApiException(401, "Malformed token signature"); }
        if (!MessageDigest.isEqual(hmac(body), given))
            throw new ApiException(401, "Invalid token signature");
        Map<String, Object> payload;
        try { payload = Json.parseObject(new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new ApiException(401, "Malformed token payload"); }
        double exp = Json.num(payload, "exp", 0);
        if (exp < System.currentTimeMillis() / 1000L)
            throw new ApiException(401, "Token has expired; please sign in again");
        String sub = Json.str(payload, "sub");
        synchronized (lock) {
            User u = sub == null ? null : users.get(sub);
            if (u == null) throw new ApiException(401, "Token user no longer exists; please sign in again");
            return u;
        }
    }

    byte[] hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    static String b64url(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    // ================= queue / challenge =================
    void queueJoin(HttpExchange ex) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        TimeControl tc = parseTimeControl(body);
        synchronized (lock) {
            pruneQueueLocked();
            for (QueueEntry e : queue.values()) {
                if (e.userId.equals(u.id) && !e.cancelled && e.gameId == null
                        && e.timeControl.equals(tc.label)) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("status", "waiting"); m.put("queueId", e.queueId);
                    sendJson(ex, 200, m); return;
                }
            }
            for (QueueEntry e : queue.values()) {
                if (!e.cancelled && e.gameId == null && !e.userId.equals(u.id)
                        && e.timeControl.equals(tc.label)) {
                    // The player who waited plays White.
                    Game g = newGameLocked(e.userId, u.id, tc);
                    e.gameId = g.id;
                    saveLocked();
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("status", "matched"); m.put("gameId", g.id); m.put("game", gameMapLocked(g));
                    sendJson(ex, 200, m); return;
                }
            }
            QueueEntry e = new QueueEntry();
            e.queueId = UUID.randomUUID().toString();
            e.userId = u.id; e.timeControl = tc.label;
            e.timeMinutes = tc.minutes; e.incrementSec = tc.incrementSec;
            e.createdAtMs = System.currentTimeMillis();
            queue.put(e.queueId, e);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("status", "waiting"); m.put("queueId", e.queueId);
            sendJson(ex, 200, m);
        }
    }

    void queuePoll(HttpExchange ex, String queueId) throws Exception {
        User u = requireAuth(ex);
        synchronized (lock) {
            QueueEntry e = queue.get(URLDecoder.decode(queueId, "UTF-8"));
            if (e == null) throw new ApiException(404, "Queue entry not found (it may have expired)");
            if (!e.userId.equals(u.id)) throw new ApiException(403, "This queue entry belongs to another user");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            if (e.cancelled) {
                m.put("status", "cancelled"); m.put("queueId", e.queueId);
            } else if (e.gameId != null) {
                Game g = games.get(e.gameId);
                m.put("status", "matched"); m.put("queueId", e.queueId);
                m.put("gameId", e.gameId);
                if (g != null) { maybeFlagLocked(g); m.put("game", gameMapLocked(g)); }
            } else {
                m.put("status", "waiting"); m.put("queueId", e.queueId);
            }
            sendJson(ex, 200, m);
        }
    }

    void queueCancel(HttpExchange ex) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        String queueId = Json.str(body, "queueId");
        synchronized (lock) {
            int cancelled = 0;
            for (QueueEntry e : queue.values()) {
                if (e.userId.equals(u.id) && !e.cancelled && e.gameId == null
                        && (queueId == null || queueId.equals(e.queueId))) {
                    e.cancelled = true; cancelled++;
                }
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", Boolean.TRUE); m.put("cancelled", Integer.valueOf(cancelled));
            sendJson(ex, 200, m);
        }
    }

    void pruneQueueLocked() {
        long now = System.currentTimeMillis();
        List<String> dead = new ArrayList<String>();
        for (QueueEntry e : queue.values())
            if (e.gameId == null && now - e.createdAtMs > QUEUE_TTL_MS) dead.add(e.queueId);
        for (String id : dead) queue.remove(id);
    }

    void challengeCreate(HttpExchange ex) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        TimeControl tc = parseTimeControl(body);
        synchronized (lock) {
            Game g = newGameLocked(u.id, null, tc); // creator plays White
            g.challengeCode = newChallengeCodeLocked();
            saveLocked();
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("code", g.challengeCode);
            m.put("gameId", g.id);
            m.put("game", gameMapLocked(g));
            sendJson(ex, 200, m);
        }
    }

    void challengeJoin(HttpExchange ex) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        String code = Json.str(body, "code");
        if (code == null || code.trim().isEmpty()) throw new ApiException(400, "Missing challenge code");
        code = code.trim().toUpperCase();
        synchronized (lock) {
            Game found = null;
            for (Game g : games.values())
                if (code.equals(g.challengeCode) && g.blackId == null && "*".equals(g.result)) { found = g; break; }
            if (found == null) throw new ApiException(404, "Challenge code not found or already joined");
            if (found.whiteId.equals(u.id)) throw new ApiException(400, "You cannot join your own challenge");
            found.blackId = u.id;
            found.lastMoveAtMs = System.currentTimeMillis();
            found.version++;
            saveLocked();
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("gameId", found.id);
            m.put("game", gameMapLocked(found));
            sendJson(ex, 200, m);
        }
    }

    String newChallengeCodeLocked() {
        String alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // no easily-confused characters
        for (int attempt = 0; attempt < 100; attempt++) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            String code = sb.toString();
            boolean clash = false;
            for (Game g : games.values())
                if (code.equals(g.challengeCode) && g.blackId == null) { clash = true; break; }
            if (!clash) return code;
        }
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    // ================= games =================
    Game newGameLocked(String whiteId, String blackId, TimeControl tc) {
        Game g = new Game();
        g.id = UUID.randomUUID().toString();
        g.whiteId = whiteId; g.blackId = blackId;
        g.timeMinutes = tc.minutes; g.incrementSec = tc.incrementSec; g.timeControl = tc.label;
        g.whiteMs = g.blackMs = Math.round(tc.minutes * 60000.0);
        g.createdAtMs = System.currentTimeMillis();
        g.lastMoveAtMs = blackId == null ? 0 : g.createdAtMs;
        g.positionKeys.add(g.board.positionKey());
        games.put(g.id, g);
        return g;
    }

    Game requireGame(String id) throws ApiException {
        Game g = games.get(id);
        if (g == null) throw new ApiException(404, "Game not found: " + id);
        return g;
    }

    void gameGet(HttpExchange ex, String id) throws Exception {
        synchronized (lock) {
            Game g = requireGame(id);
            maybeFlagLocked(g);
            sendJson(ex, 200, gameMapLocked(g));
        }
    }

    void gameEvents(HttpExchange ex, String id, Map<String, String> query) throws Exception {
        long since = 0;
        String s = query.get("since");
        if (s != null) try { since = Long.parseLong(s); } catch (NumberFormatException ignored) {}
        long deadline = System.currentTimeMillis() + LONG_POLL_MS;
        while (true) {
            synchronized (lock) {
                Game g = requireGame(id);
                maybeFlagLocked(g);
                if (g.version > since || System.currentTimeMillis() >= deadline) {
                    sendJson(ex, 200, gameMapLocked(g));
                    return;
                }
            }
            Thread.sleep(200);
        }
    }

    void gameMove(HttpExchange ex, String id) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        String uci = Json.str(body, "uci");
        if (uci == null) uci = Json.str(body, "move");
        if (uci == null || uci.trim().isEmpty()) throw new ApiException(400, "Missing uci move (e.g. \"e2e4\")");
        uci = uci.trim().toLowerCase();
        synchronized (lock) {
            Game g = requireGame(id);
            boolean isWhite = u.id.equals(g.whiteId);
            boolean isBlack = u.id.equals(g.blackId);
            if (!isWhite && !isBlack) throw new ApiException(403, "You are not a player in this game");
            if (g.blackId == null) throw new ApiException(400, "Game has not started yet (waiting for opponent)");
            if (!"*".equals(g.result))
                throw new ApiException(400, "Game is already finished (" + g.result + ")").withGame(gameMapLocked(g));
            if (maybeFlagLocked(g))
                throw new ApiException(400, "Time out: the game ended on the clock (" + g.result + ")")
                        .withGame(gameMapLocked(g));
            if (g.board.whiteToMove != isWhite)
                throw new ApiException(400, "Not your turn: it is " + (g.board.whiteToMove ? "White" : "Black") + " to move")
                        .withGame(gameMapLocked(g));
            Move move = null;
            for (Move m : g.board.legalMoves()) {
                if (m.uci().equals(uci)) { move = m; break; }
                // Promotion without a piece letter defaults to queen.
                if (uci.length() == 4 && m.promo == 5
                        && Board.squareName(m.from).equals(uci.substring(0, 2))
                        && Board.squareName(m.to).equals(uci.substring(2, 4))) move = m;
            }
            if (move == null)
                throw new ApiException(400, "Illegal move: " + uci + " is not legal in this position")
                        .withGame(gameMapLocked(g));

            long now = System.currentTimeMillis();
            long elapsed = g.lastMoveAtMs == 0 ? 0 : Math.max(0, now - g.lastMoveAtMs);
            if (isWhite) g.whiteMs = Math.max(0, g.whiteMs - elapsed) + g.incrementSec * 1000L;
            else g.blackMs = Math.max(0, g.blackMs - elapsed) + g.incrementSec * 1000L;

            String san = g.board.san(move);
            g.board = g.board.apply(move);
            g.moves.add(move.uci());
            g.sans.add(san);
            g.positionKeys.add(g.board.positionKey());
            if (g.drawOfferBy != null && !g.drawOfferBy.equals(u.id)) g.drawOfferBy = null; // moving declines
            g.lastMoveAtMs = now;

            int state = g.board.gameState();
            if (state == 1) finishLocked(g, "1-0", "checkmate");
            else if (state == -1) finishLocked(g, "0-1", "checkmate");
            else if (state == 2) {
                String reason;
                if (g.board.legalMoves().isEmpty()) reason = "stalemate";
                else if (g.board.insufficientMaterial()) reason = "insufficient material";
                else reason = "fifty-move rule";
                finishLocked(g, "1/2-1/2", reason);
            } else {
                int occurrences = 0;
                String key = g.board.positionKey();
                for (String k : g.positionKeys) if (k.equals(key)) occurrences++;
                if (occurrences >= 3) finishLocked(g, "1/2-1/2", "threefold repetition");
            }
            g.version++;
            saveLocked();
            sendJson(ex, 200, gameMapLocked(g));
        }
    }

    void gameResign(HttpExchange ex, String id) throws Exception {
        User u = requireAuth(ex);
        readBody(ex);
        synchronized (lock) {
            Game g = requireGame(id);
            requirePlayer(g, u);
            if (g.blackId == null) throw new ApiException(400, "Game has not started yet (waiting for opponent)");
            if (!"*".equals(g.result)) throw new ApiException(400, "Game is already finished (" + g.result + ")");
            maybeFlagLocked(g);
            if (!"*".equals(g.result)) { sendJson(ex, 200, gameMapLocked(g)); return; }
            boolean isWhite = u.id.equals(g.whiteId);
            finishLocked(g, isWhite ? "0-1" : "1-0", "resignation");
            g.version++;
            saveLocked();
            sendJson(ex, 200, gameMapLocked(g));
        }
    }

    void gameDraw(HttpExchange ex, String id) throws Exception {
        User u = requireAuth(ex);
        Map<String, Object> body = readBody(ex);
        String action = Json.str(body, "action");
        if (action == null) action = "offer";
        action = action.trim().toLowerCase();
        synchronized (lock) {
            Game g = requireGame(id);
            requirePlayer(g, u);
            if (g.blackId == null) throw new ApiException(400, "Game has not started yet (waiting for opponent)");
            if (!"*".equals(g.result)) throw new ApiException(400, "Game is already finished (" + g.result + ")");
            if ("offer".equals(action)) {
                if (g.drawOfferBy != null && !g.drawOfferBy.equals(u.id)) {
                    // Offering back while an offer is pending accepts it.
                    finishLocked(g, "1/2-1/2", "draw agreement");
                    g.version++; saveLocked();
                } else if (g.drawOfferBy == null) {
                    g.drawOfferBy = u.id;
                    g.version++; saveLocked();
                }
            } else if ("accept".equals(action)) {
                if (g.drawOfferBy == null) throw new ApiException(400, "There is no draw offer to accept");
                if (g.drawOfferBy.equals(u.id)) throw new ApiException(400, "You cannot accept your own draw offer");
                finishLocked(g, "1/2-1/2", "draw agreement");
                g.version++; saveLocked();
            } else if ("decline".equals(action)) {
                if (g.drawOfferBy == null) throw new ApiException(400, "There is no draw offer to decline");
                if (g.drawOfferBy.equals(u.id)) throw new ApiException(400, "You cannot decline your own draw offer");
                g.drawOfferBy = null;
                g.version++; saveLocked();
            } else {
                throw new ApiException(400, "Unknown draw action '" + action + "' (use offer, accept or decline)");
            }
            sendJson(ex, 200, gameMapLocked(g));
        }
    }

    void gameRematch(HttpExchange ex, String id) throws Exception {
        User u = requireAuth(ex);
        readBody(ex);
        synchronized (lock) {
            Game g = requireGame(id);
            requirePlayer(g, u);
            if ("*".equals(g.result)) throw new ApiException(400, "Rematch is only available after the game finishes");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            if (g.rematchGameId != null) {
                m.put("status", "created");
                m.put("rematchGameId", g.rematchGameId);
                m.put("game", gameMapLocked(g));
                Game ng = games.get(g.rematchGameId);
                if (ng != null) m.put("newGame", gameMapLocked(ng));
                sendJson(ex, 200, m); return;
            }
            boolean added = g.rematchBy.add(u.id);
            if (g.rematchBy.contains(g.whiteId) && g.rematchBy.contains(g.blackId)) {
                TimeControl tc = new TimeControl(g.timeMinutes, g.incrementSec);
                Game ng = newGameLocked(g.blackId, g.whiteId, tc); // colours swapped
                g.rematchGameId = ng.id;
                g.version++;
                saveLocked();
                m.put("status", "created");
                m.put("rematchGameId", ng.id);
                m.put("game", gameMapLocked(g));
                m.put("newGame", gameMapLocked(ng));
            } else {
                if (added) { g.version++; saveLocked(); }
                m.put("status", "waiting");
                m.put("rematchGameId", null);
                m.put("game", gameMapLocked(g));
            }
            sendJson(ex, 200, m);
        }
    }

    void requirePlayer(Game g, User u) throws ApiException {
        if (!u.id.equals(g.whiteId) && !u.id.equals(g.blackId))
            throw new ApiException(403, "You are not a player in this game");
    }

    /** Ends the game and applies Elo once. Caller bumps version and saves. */
    void finishLocked(Game g, String result, String reason) {
        if (!"*".equals(g.result)) return;
        g.result = result;
        g.reason = reason;
        g.drawOfferBy = null;
        if (!g.ratedApplied && g.blackId != null && !g.whiteId.equals(g.blackId)) {
            User w = users.get(g.whiteId), b = users.get(g.blackId);
            if (w != null && b != null) {
                double scoreW = "1-0".equals(result) ? 1.0 : "0-1".equals(result) ? 0.0 : 0.5;
                double expectedW = 1.0 / (1.0 + Math.pow(10.0, (b.rating - w.rating) / 400.0));
                int deltaW = (int) Math.round(32.0 * (scoreW - expectedW));
                int deltaB = (int) Math.round(32.0 * ((1.0 - scoreW) - (1.0 - expectedW)));
                w.rating += deltaW; b.rating += deltaB;
                g.whiteRatingDelta = Integer.valueOf(deltaW);
                g.blackRatingDelta = Integer.valueOf(deltaB);
                g.ratedApplied = true;
            }
        }
    }

    /** Flags the side to move if its clock has run out. Returns true if the game just ended. */
    boolean maybeFlagLocked(Game g) {
        if (g.blackId == null || !"*".equals(g.result) || g.lastMoveAtMs == 0) return false;
        long elapsed = System.currentTimeMillis() - g.lastMoveAtMs;
        boolean whiteToMove = g.board.whiteToMove;
        long remaining = (whiteToMove ? g.whiteMs : g.blackMs) - elapsed;
        if (remaining > 0) return false;
        if (whiteToMove) g.whiteMs = 0; else g.blackMs = 0;
        // Timeout is a draw if the opponent cannot possibly checkmate.
        if (cannotMate(g.board, !whiteToMove)) finishLocked(g, "1/2-1/2", "timeout vs insufficient material");
        else finishLocked(g, whiteToMove ? "0-1" : "1-0", "timeout");
        g.version++;
        saveLocked();
        return true;
    }

    static boolean cannotMate(Board board, boolean white) {
        int minors = 0;
        for (int i = 0; i < 64; i++) {
            int p = board.sq[i];
            if (p == 0 || (p > 0) != white) continue;
            int t = Math.abs(p);
            if (t == 1 || t == 4 || t == 5) return false;
            if (t == 2 || t == 3) minors++;
        }
        return minors <= 1;
    }

    // ================= state -> JSON =================
    Map<String, Object> userMap(User u) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", u.id); m.put("name", u.name); m.put("type", u.type);
        m.put("rating", Integer.valueOf(u.rating));
        return m;
    }

    Map<String, Object> playerMapLocked(String userId) {
        if (userId == null) return null;
        User u = users.get(userId);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", userId);
        m.put("name", u == null ? "Player" : u.name);
        m.put("rating", Integer.valueOf(u == null ? 1200 : u.rating));
        return m;
    }

    Map<String, Object> gameMapLocked(Game g) {
        long whiteMs = g.whiteMs, blackMs = g.blackMs;
        if (g.blackId != null && "*".equals(g.result) && g.lastMoveAtMs != 0) {
            long elapsed = Math.max(0, System.currentTimeMillis() - g.lastMoveAtMs);
            if (g.board.whiteToMove) whiteMs = Math.max(0, whiteMs - elapsed);
            else blackMs = Math.max(0, blackMs - elapsed);
        }
        String whiteName = nameOfLocked(g.whiteId);
        String blackName = g.blackId == null ? "Waiting for opponent" : nameOfLocked(g.blackId);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", g.id);
        m.put("white", playerMapLocked(g.whiteId));
        m.put("black", playerMapLocked(g.blackId));
        m.put("fen", g.board.toFen());
        m.put("moves", new ArrayList<String>(g.moves));
        m.put("sans", new ArrayList<String>(g.sans));
        m.put("pgn", Pgn.export(whiteName, blackName, g.result, Board.start(),
                new ArrayList<String>(g.sans), false));
        m.put("whiteMs", Long.valueOf(whiteMs));
        m.put("blackMs", Long.valueOf(blackMs));
        m.put("turn", g.board.whiteToMove ? "white" : "black");
        m.put("result", g.result);
        m.put("reason", g.reason);
        m.put("drawOfferBy", g.drawOfferBy);
        m.put("version", Long.valueOf(g.version));
        m.put("timeMinutes", numberValue(g.timeMinutes));
        m.put("incrementSec", Integer.valueOf(g.incrementSec));
        m.put("timeControl", g.timeControl);
        m.put("rematchGameId", g.rematchGameId);
        m.put("rematchRequestedBy", new ArrayList<String>(g.rematchBy));
        m.put("status", g.blackId == null ? "waiting" : "*".equals(g.result) ? "active" : "finished");
        if (g.blackId == null && g.challengeCode != null) m.put("challengeCode", g.challengeCode);
        m.put("whiteRatingDelta", g.whiteRatingDelta);
        m.put("blackRatingDelta", g.blackRatingDelta);
        m.put("createdAt", Long.valueOf(g.createdAtMs));
        return m;
    }

    String nameOfLocked(String userId) {
        User u = userId == null ? null : users.get(userId);
        return u == null ? "Player" : u.name;
    }

    static Object numberValue(double d) {
        if (d == Math.floor(d)) return Long.valueOf((long) d);
        return Double.valueOf(d);
    }

    // ================= time control =================
    static class TimeControl {
        final double minutes; final int incrementSec; final String label;
        TimeControl(double minutes, int incrementSec) {
            this.minutes = minutes; this.incrementSec = incrementSec;
            this.label = fmtNum(minutes) + "+" + incrementSec;
        }
    }

    TimeControl parseTimeControl(Map<String, Object> body) throws ApiException {
        double minutes = Json.num(body, "timeMinutes", -1);
        double inc = Json.num(body, "incrementSec", -1);
        String tc = Json.str(body, "timeControl");
        if (tc != null && tc.contains("+")) {
            String[] parts = tc.trim().split("\\+");
            try {
                if (minutes < 0) minutes = Double.parseDouble(parts[0].trim());
                if (inc < 0 && parts.length > 1) inc = Double.parseDouble(parts[1].trim());
            } catch (NumberFormatException e) {
                throw new ApiException(400, "Bad timeControl '" + tc + "' (expected e.g. \"10+0\")");
            }
        }
        if (minutes < 0) minutes = 10;
        if (inc < 0) inc = 0;
        if (minutes <= 0 || minutes > 180) throw new ApiException(400, "timeMinutes must be between 0 and 180");
        if (inc < 0 || inc > 60) throw new ApiException(400, "incrementSec must be between 0 and 60");
        return new TimeControl(minutes, (int) Math.round(inc));
    }

    static String fmtNum(double d) {
        if (d == Math.floor(d)) return Long.toString((long) d);
        String s = Double.toString(d);
        return s;
    }

    // ================= persistence =================
    void saveLocked() {
        try {
            Map<String, Object> root = new LinkedHashMap<String, Object>();
            List<Object> us = new ArrayList<Object>();
            for (User u : users.values()) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", u.id); m.put("name", u.name); m.put("type", u.type);
                m.put("rating", Integer.valueOf(u.rating));
                us.add(m);
            }
            root.put("users", us);
            List<Object> gs = new ArrayList<Object>();
            for (Game g : games.values()) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", g.id); m.put("whiteId", g.whiteId); m.put("blackId", g.blackId);
                m.put("challengeCode", g.challengeCode);
                m.put("moves", new ArrayList<String>(g.moves));
                m.put("sans", new ArrayList<String>(g.sans));
                m.put("whiteMs", Long.valueOf(g.whiteMs)); m.put("blackMs", Long.valueOf(g.blackMs));
                m.put("lastMoveAtMs", Long.valueOf(g.lastMoveAtMs));
                m.put("result", g.result); m.put("reason", g.reason);
                m.put("drawOfferBy", g.drawOfferBy);
                m.put("version", Long.valueOf(g.version));
                m.put("timeMinutes", numberValue(g.timeMinutes));
                m.put("incrementSec", Integer.valueOf(g.incrementSec));
                m.put("timeControl", g.timeControl);
                m.put("rematchGameId", g.rematchGameId);
                m.put("rematchBy", new ArrayList<String>(g.rematchBy));
                m.put("ratedApplied", Boolean.valueOf(g.ratedApplied));
                m.put("whiteRatingDelta", g.whiteRatingDelta);
                m.put("blackRatingDelta", g.blackRatingDelta);
                m.put("createdAtMs", Long.valueOf(g.createdAtMs));
                gs.add(m);
            }
            root.put("games", gs);
            File parent = dataFile.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(dataFile.getPath() + ".tmp");
            Files.write(tmp.toPath(), Json.stringify(root).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), dataFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.err.println("WARNING: could not save data to " + dataFile.getPath() + ": " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    void load() {
        synchronized (lock) {
            if (!dataFile.exists()) return;
            try {
                String text = new String(Files.readAllBytes(dataFile.toPath()), StandardCharsets.UTF_8);
                if (text.trim().isEmpty()) return;
                Map<String, Object> root = Json.parseObject(text);
                Object us = root.get("users");
                if (us instanceof List) for (Object o : (List<Object>) us) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> m = (Map<String, Object>) o;
                    User u = new User();
                    u.id = Json.str(m, "id"); u.name = cleanName(Json.str(m, "name"), "Player");
                    u.type = Json.str(m, "type") == null ? "guest" : Json.str(m, "type");
                    u.rating = (int) Json.num(m, "rating", 1200);
                    if (u.id != null) users.put(u.id, u);
                }
                Object gs = root.get("games");
                if (gs instanceof List) for (Object o : (List<Object>) gs) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> m = (Map<String, Object>) o;
                    Game g = new Game();
                    g.id = Json.str(m, "id");
                    if (g.id == null) continue;
                    g.whiteId = Json.str(m, "whiteId"); g.blackId = Json.str(m, "blackId");
                    g.challengeCode = Json.str(m, "challengeCode");
                    g.whiteMs = (long) Json.num(m, "whiteMs", 600000);
                    g.blackMs = (long) Json.num(m, "blackMs", 600000);
                    g.result = Json.str(m, "result") == null ? "*" : Json.str(m, "result");
                    g.reason = Json.str(m, "reason");
                    g.drawOfferBy = Json.str(m, "drawOfferBy");
                    g.version = (long) Json.num(m, "version", 1);
                    g.timeMinutes = Json.num(m, "timeMinutes", 10);
                    g.incrementSec = (int) Json.num(m, "incrementSec", 0);
                    g.timeControl = Json.str(m, "timeControl") == null
                            ? fmtNum(g.timeMinutes) + "+" + g.incrementSec : Json.str(m, "timeControl");
                    g.rematchGameId = Json.str(m, "rematchGameId");
                    g.ratedApplied = Json.bool(m, "ratedApplied", false);
                    Object wd = m.get("whiteRatingDelta"), bd = m.get("blackRatingDelta");
                    g.whiteRatingDelta = wd instanceof Number ? Integer.valueOf(((Number) wd).intValue()) : null;
                    g.blackRatingDelta = bd instanceof Number ? Integer.valueOf(((Number) bd).intValue()) : null;
                    g.createdAtMs = (long) Json.num(m, "createdAtMs", System.currentTimeMillis());
                    Object rb = m.get("rematchBy");
                    if (rb instanceof List) for (Object r : (List<Object>) rb)
                        if (r instanceof String) g.rematchBy.add((String) r);
                    // Replay moves to rebuild the board (validates stored history).
                    g.board = Board.start();
                    g.positionKeys.add(g.board.positionKey());
                    Object mv = m.get("moves");
                    if (mv instanceof List) for (Object mo : (List<Object>) mv) {
                        if (!(mo instanceof String)) continue;
                        String uci = ((String) mo).toLowerCase();
                        Move found = null;
                        for (Move cand : g.board.legalMoves())
                            if (cand.uci().equals(uci)) { found = cand; break; }
                        if (found == null) throw new IllegalStateException(
                                "Stored move " + uci + " in game " + g.id + " is not legal");
                        g.sans.add(g.board.san(found));
                        g.board = g.board.apply(found);
                        g.moves.add(uci);
                        g.positionKeys.add(g.board.positionKey());
                    }
                    // Clocks pause while the server is down: restart the turn clock now.
                    g.lastMoveAtMs = (g.blackId != null && "*".equals(g.result))
                            ? System.currentTimeMillis() : 0;
                    games.put(g.id, g);
                }
                System.out.println("Loaded " + users.size() + " users, " + games.size()
                        + " games from " + dataFile.getPath());
            } catch (Exception e) {
                System.err.println("WARNING: could not load " + dataFile.getPath() + " (" + e.getMessage()
                        + "); moving it aside and starting empty.");
                try {
                    Files.move(dataFile.toPath(),
                            new File(dataFile.getPath() + ".corrupt-" + System.currentTimeMillis()).toPath());
                } catch (IOException ignored) {}
                users.clear(); games.clear();
            }
        }
    }

    // ================= HTTP helpers =================
    void cors(HttpExchange ex) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Authorization, Content-Type");
        ex.getResponseHeaders().set("Access-Control-Max-Age", "86400");
    }

    Map<String, Object> readBody(HttpExchange ex) throws Exception {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) != -1) {
            buf.write(chunk, 0, n);
            if (buf.size() > MAX_BODY_BYTES) throw new ApiException(413, "Request body too large");
        }
        String text = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) return new LinkedHashMap<String, Object>();
        try { return Json.parseObject(text); }
        catch (IllegalArgumentException e) { throw new ApiException(400, "Invalid JSON body: " + e.getMessage()); }
    }

    void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        OutputStream os = ex.getResponseBody();
        os.write(bytes);
        os.close();
    }

    void sendErrorQuietly(HttpExchange ex, int status, String message, Map<String, Object> extra) {
        try {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("error", message == null ? "Error" : message);
            if (extra != null) m.putAll(extra);
            sendJson(ex, status, m);
        } catch (Exception ignored) {
            try { ex.close(); } catch (Exception ignored2) {}
        }
    }

    /** Small JSON-over-HTTP client used only for Google's OAuth endpoints. */
    Map<String, Object> httpJson(String method, String url, String body, String contentType) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept", "application/json");
        if (body != null) {
            conn.setDoOutput(true);
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.close();
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = "";
        if (in != null) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096]; int n;
            while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
            text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
        Map<String, Object> parsed = null;
        if (!text.trim().isEmpty()) {
            try { parsed = Json.parseObject(text); } catch (IllegalArgumentException ignored) {}
        }
        if (status >= 400) {
            String detail = parsed == null ? ("HTTP " + status)
                    : Json.str(parsed, "error_description") != null ? Json.str(parsed, "error_description")
                    : Json.str(parsed, "error") != null ? Json.str(parsed, "error") : "HTTP " + status;
            // For the token exchange the caller wants the parsed error body.
            if (parsed != null && url.contains("/token")) return parsed;
            throw new ApiException(502, detail);
        }
        if (parsed == null) throw new ApiException(502, "Unexpected non-JSON response from Google");
        return parsed;
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (raw == null || raw.isEmpty()) return m;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq < 0) m.put(URLDecoder.decode(pair, "UTF-8"), "");
                else m.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {}
        }
        return m;
    }

    static String cleanName(String name, String def) {
        if (name == null) return def;
        String n = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (n.isEmpty()) return def;
        return n.length() > 40 ? n.substring(0, 40) : n;
    }

    static String sanitizeId(String id) {
        if (id == null) return "";
        String s = id.replaceAll("[^A-Za-z0-9_-]", "");
        return s.length() > 64 ? s.substring(0, 64) : s;
    }
}
