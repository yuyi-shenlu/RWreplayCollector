package rw2;

import java.io.BufferedReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replay-control javaagent for Rusted Warfare 1.15 (desktop JVM).
 *
 * Mount together with a snapshot agent (for example rw-agent.jar on port 41234):
 *
 *   java -javaagent:rw2-replay-agent.jar=port=41235,log=replay-agent.log ...
 *
 * The agent opens a line-delimited JSON socket on 127.0.0.1:41235 and lets an
 * external driver load a .replay file into the running game, change playback
 * speed, inspect / switch the local team, and query playback status.
 *
 * Everything is done through reflection on obfuscated 1.15 class names, so the
 * game jar is not needed at build time. The agent does not modify game files
 * and does not write back into replay files.
 *
 * Obfuscated mapping used by this agent (Rusted Warfare 1.15 desktop):
 *   GameEngine   = com.corrodinggames.rts.gameFramework.l
 *                  getInstance() = B()
 *                  field bt      = game speed (float)
 *                  field bs      = local team object
 *                  field bv/aq/cS= pause / disable flags cleared before playback
 *                  field bx      = tick counter
 *                  field bL      = map name
 *   ReplayEngine = com.corrodinggames.rts.gameFramework.ba
 *                  c(String path) = load replay
 *                  field P / s    = playing / finished flags
 *   Team         = com.corrodinggames.rts.game.n
 *                  d() = all teams, field k = team id, field w = AI flag
 *
 * Wire protocol (one JSON object per line):
 *   request : {"cmd":"loadReplay","path":"rw2_probe/xxx.replay","speed":1.0,"team":0}
 *             {"cmd":"speed","speed":2.0}
 *             {"cmd":"status"}
 *             {"cmd":"teams"}
 *             {"cmd":"setTeam","id":0}
 *             {"cmd":"quit"}
 *   response: {"type":"result","cmd":"...","status":"...","message":"..."}
 */
public final class ReplayAgent {
    private static final String GAME_ENGINE_CLASS = "com.corrodinggames.rts.gameFramework.l";
    private static final String REPLAY_ENGINE_CLASS = "com.corrodinggames.rts.gameFramework.ba";
    private static final String TEAM_CLASS = "com.corrodinggames.rts.game.n";

    private static final int UNKNOWN_TEAM_ID = -999;
    private static final int DEFAULT_PORT = 41235;

    private static PrintWriter log;
    private static volatile int targetTeamId = -1;
    private static volatile double pendingSpeed = -1.0;
    private static volatile boolean loadInProgress = false;

    private ReplayAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        int port = DEFAULT_PORT;
        String logPath = "rw2-replay-agent.log";
        if (agentArgs != null) {
            for (String item : agentArgs.split(",")) {
                int eq = item.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = item.substring(0, eq).trim();
                String value = item.substring(eq + 1).trim();
                if ("port".equals(key)) {
                    port = Integer.parseInt(value);
                } else if ("log".equals(key)) {
                    logPath = value;
                }
            }
        }
        try {
            log = new PrintWriter(new FileWriter(logPath, true), true);
        } catch (Throwable t) {
            log = new PrintWriter(System.err, true);
        }
        info("premain ok port=" + port + " gameClass=" + GAME_ENGINE_CLASS);

        final int listenPort = port;
        Thread server = new Thread(new Runnable() {
            @Override
            public void run() {
                serve(listenPort);
            }
        }, "rw2-replay-agent");
        server.setDaemon(true);
        server.start();
        startTeamCorrector();
    }

    // ------------------------------------------------------------------ server

    private static void serve(int port) {
        ServerSocket serverSocket;
        try {
            serverSocket = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"));
            info("listening 127.0.0.1:" + port);
        } catch (Throwable t) {
            error("bind failed", t);
            return;
        }
        while (true) {
            try {
                Socket socket = serverSocket.accept();
                socket.setTcpNoDelay(true);
                info("client " + socket.getRemoteSocketAddress());
                Thread worker = new Thread(new Client(socket), "rw2-replay-client");
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable t) {
                error("accept failed", t);
                sleep(500L);
            }
        }
    }

    private static synchronized void reply(OutputStream out, String status, String cmd, String message) {
        try {
            String line = "{\"type\":\"result\",\"cmd\":\"" + esc(cmd)
                    + "\",\"status\":\"" + esc(status) + "\""
                    + (message == null ? "" : ",\"message\":\"" + esc(message) + "\"")
                    + "}\n";
            out.write(line.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignored) {
            // client already gone
        }
    }

    // -------------------------------------------------------------- loadReplay

    private static void scheduleLoad(final String path) {
        Class<?> engineClass = loadGameEngineClass();
        if (engineClass == null) {
            return;
        }
        try {
            Object engine = getEngine(engineClass);
            if (engine == null) {
                info("engine is null, retry in 2s");
                sleep(2000L);
                engine = getEngine(engineClass);
            }
            if (engine == null) {
                info("engine still null, abort loadReplay");
                return;
            }
            Method queue = findMethod(engineClass, "a", Runnable.class);
            if (queue == null) {
                info("no queue method, run direct");
                doLoad(engine, engineClass, path);
                return;
            }
            queue.invoke(engine, new Runnable() {
                @Override
                public void run() {
                    try {
                        Object current = getEngine(loadGameEngineClass());
                        doLoad(current, loadGameEngineClass(), path);
                    } catch (Throwable t) {
                        error("queued load failed", t);
                    }
                }
            });
            info("loadReplay queued: " + path);
        } catch (Throwable t) {
            error("scheduleLoad failed", t);
        }
    }

    private static void doLoad(Object engine, Class<?> engineClass, String path) {
        long startedAt = System.currentTimeMillis();
        try {
            Field field = field(engineClass, "bv");
            if (field != null) {
                field.setBoolean(engine, false);
            }
            Object replayEngine = replayEngine(engine);
            if (replayEngine == null) {
                info("load failed: replayEngine null");
                return;
            }
            Method loadMethod = findMethod(replayEngine.getClass(), "c", String.class);
            if (loadMethod == null) {
                info("load failed: ReplayEngine.c(String) not found");
                return;
            }
            Object loadResult = loadMethod.invoke(replayEngine, path);
            info("ReplayEngine.c returned: " + loadResult);
            if (Boolean.FALSE.equals(loadResult)) {
                return;
            }
            if (pendingSpeed > 0.0) {
                scheduleSpeed(pendingSpeed);
            }

            // Close the LibRocket menu so the replay starts playing.
            Class<?> scriptEngineClass = Class.forName("com.corrodinggames.librocket.scripts.ScriptEngine");
            Object scriptEngine = scriptEngineClass.getMethod("getInstance", new Class[0])
                    .invoke(null, new Object[0]);
            Object root = scriptEngineClass.getMethod("getRootNoCheck", new Class[0])
                    .invoke(scriptEngine, new Object[0]);
            root.getClass().getMethod("resumeNonMenu", new Class[0]).invoke(root, new Object[0]);

            if (pendingSpeed > 0.0) {
                scheduleSpeed(pendingSpeed);
            }
            info("replay loaded and menu closed in " + (System.currentTimeMillis() - startedAt) + "ms");
            setGamePaused(false);

            field = field(engineClass, "aq");
            if (field != null) {
                field.setBoolean(engine, false);
            }
            field = field(engineClass, "cS");
            if (field != null) {
                field.setBoolean(engine, false);
            }

            // Optionally switch the local team (camera / fog / orders follow it).
            try {
                Field localTeamField = field(engineClass, "bs");
                if (localTeamField != null) {
                    Object localTeam = localTeamField.get(engine);
                    info("local team before: " + localTeam);
                    Class<?> teamClass = Class.forName(TEAM_CLASS);
                    Object[] teams = (Object[]) teamClass.getMethod("d", new Class[0])
                            .invoke(null, new Object[0]);
                    if (teams != null && teams.length > 0) {
                        Object picked = null;
                        Field idField = field(teamClass, "k");
                        if (targetTeamId >= 0) {
                            for (Object candidate : teams) {
                                if (candidate != null && idField != null && idField.getInt(candidate) == targetTeamId) {
                                    picked = candidate;
                                    break;
                                }
                            }
                        }
                        if (picked == null) {
                            picked = teams[teams.length - 1];
                            info("target team " + targetTeamId + " not found, fallback last");
                        }
                        localTeamField.set(engine, picked);
                        info("local team set to " + picked + " (target=" + targetTeamId
                                + ", all=" + teams.length + ")");
                    }
                }
            } catch (Throwable t) {
                info("switch local team failed: " + t);
            }
            loadInProgress = false;
            info("engine unpaused (aq=false, cS=false)");
        } catch (Throwable t) {
            error("doLoad failed", t);
        } finally {
            loadInProgress = false;
        }
    }

    // ------------------------------------------------------------------- teams

    private static String teamsInfo() {
        StringBuilder sb = new StringBuilder();
        try {
            Class<?> teamClass = Class.forName(TEAM_CLASS);
            Object[] teams = (Object[]) teamClass.getMethod("d", new Class[0])
                    .invoke(null, new Object[0]);
            if (teams == null) {
                return "teams=null";
            }
            Field idField = field(teamClass, "k");
            Field aiField = field(teamClass, "w");
            sb.append("count=").append(teams.length);
            for (int i = 0; i < teams.length; ++i) {
                Object team = teams[i];
                if (team == null) {
                    sb.append(" | [").append(i).append("] null");
                    continue;
                }
                int id = idField == null ? UNKNOWN_TEAM_ID : idField.getInt(team);
                boolean ai = aiField != null && aiField.getBoolean(team);
                sb.append(" | [").append(i).append("] id=").append(id)
                        .append(" ai=").append(ai)
                        .append(" cls=").append(team.getClass().getSimpleName());
            }
            Object engine = getEngine(loadGameEngineClass());
            if (engine != null) {
                Field localTeamField = field(loadGameEngineClass(), "bs");
                Object localTeam = localTeamField == null ? null : localTeamField.get(engine);
                sb.append(" || current bs id=")
                        .append(localTeam == null || idField == null
                                ? "null" : String.valueOf(idField.getInt(localTeam)));
            }
        } catch (Throwable t) {
            error("teamsInfo failed", t);
            sb.append(" error=").append(t);
        }
        return sb.toString();
    }

    private static void scheduleSetTeam(final int teamId) {
        final Class<?> engineClass = loadGameEngineClass();
        if (engineClass == null) {
            return;
        }
        try {
            final Object engine = getEngine(engineClass);
            if (engine == null) {
                info("engine null, cannot setTeam");
                return;
            }
            Method queue = findMethod(engineClass, "a", Runnable.class);
            Runnable job = new Runnable() {
                @Override
                public void run() {
                    try {
                        Class<?> teamClass = Class.forName(TEAM_CLASS);
                        Object[] teams = (Object[]) teamClass.getMethod("d", new Class[0])
                                .invoke(null, new Object[0]);
                        Field idField = field(teamClass, "k");
                        Object picked = null;
                        for (Object team : teams) {
                            if (team == null || idField == null || idField.getInt(team) != teamId) {
                                continue;
                            }
                            picked = team;
                            break;
                        }
                        Field localTeamField = field(engineClass, "bs");
                        if (picked == null) {
                            info("setTeam: id " + teamId + " not found, stop auto-correct");
                            targetTeamId = -1;
                            return;
                        }
                        Object localTeam = localTeamField.get(engine);
                        int currentId = localTeam == null || idField == null
                                ? UNKNOWN_TEAM_ID : idField.getInt(localTeam);
                        info("setTeam before=" + (localTeam == null ? "null" : localTeam.getClass().getName())
                                + " k=" + currentId);
                        localTeamField.set(engine, picked);
                        int pickedId = idField == null ? UNKNOWN_TEAM_ID : idField.getInt(picked);
                        info("setTeam applied id=" + teamId + " (picked.k=" + pickedId + ")");
                    } catch (Throwable t) {
                        error("setTeam job failed", t);
                    }
                }
            };
            if (queue == null) {
                job.run();
            } else {
                queue.invoke(engine, job);
            }
            info("setTeam queued id=" + teamId);
        } catch (Throwable t) {
            error("scheduleSetTeam failed", t);
        }
    }

    private static int currentBsTeamId() {
        try {
            Class<?> engineClass = loadGameEngineClass();
            Object engine = getEngine(engineClass);
            if (engine == null) {
                return UNKNOWN_TEAM_ID;
            }
            Field localTeamField = field(engineClass, "bs");
            if (localTeamField == null) {
                return UNKNOWN_TEAM_ID;
            }
            Object localTeam = localTeamField.get(engine);
            if (localTeam == null) {
                return UNKNOWN_TEAM_ID;
            }
            Class<?> teamClass = Class.forName(TEAM_CLASS);
            Field idField = field(teamClass, "k");
            if (idField == null) {
                idField = field(localTeam.getClass(), "k");
            }
            if (idField == null) {
                return UNKNOWN_TEAM_ID;
            }
            return idField.getInt(localTeam);
        } catch (Throwable t) {
            return UNKNOWN_TEAM_ID;
        }
    }

    /**
     * The game sometimes resets the local spectator view back to the spectator
     * team while a replay is playing; this thread keeps re-applying setTeam.
     */
    private static void startTeamCorrector() {
        Thread corrector = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        if (loadInProgress) {
                            sleep(300L);
                            continue;
                        }
                        int target = targetTeamId;
                        int current;
                        if (target >= 0
                                && (current = currentBsTeamId()) != UNKNOWN_TEAM_ID
                                && current != target) {
                            info("auto-correct: bs.k=" + current + " != target=" + target + ", re-setting");
                            scheduleSetTeam(target);
                        }
                    } catch (Throwable t) {
                        error("teamCorrector", t);
                    }
                    sleep(300L);
                }
            }
        }, "rw2-team-corrector");
        corrector.setDaemon(true);
        corrector.setPriority(1);
        corrector.start();
        info("team corrector started");
    }

    // ------------------------------------------------------------------- speed

    private static void scheduleSpeed(double speed) {
        try {
            if (!(speed > 0.0) || Double.isInfinite(speed) || Double.isNaN(speed)) {
                info("invalid game speed: " + speed);
                return;
            }
            Class<?> engineClass = loadGameEngineClass();
            Object engine = engineClass == null ? null : getEngine(engineClass);
            if (engine == null) {
                info("game speed set failed: engine null");
                return;
            }
            Field speedField = field(engineClass, "bt");
            if (speedField == null) {
                info("game speed set failed: GameEngine.bt not found");
                return;
            }
            speedField.setFloat(engine, (float) speed);
            info("game speed set: " + speed + " actual=" + speedField.getFloat(engine));
        } catch (Throwable t) {
            error("game speed set failed", t);
        }
    }

    // ------------------------------------------------------------------- state

    private static void setGamePaused(boolean paused) {
        try {
            Class<?> gmmClass = Class.forName("com.corrodinggames.librocket.a");
            Method instanceMethod = null;
            for (Method m : gmmClass.getDeclaredMethods()) {
                if (m.getName().equals("a")
                        && m.getParameterCount() == 0
                        && Modifier.isStatic(m.getModifiers())) {
                    instanceMethod = m;
                    break;
                }
            }
            Object gmm = instanceMethod == null ? null : instanceMethod.invoke(null, new Object[0]);
            if (gmm == null) {
                info("GMM instance null");
                return;
            }
            Method pauseMethod = findMethod(gmmClass, "a", Boolean.TYPE);
            if (pauseMethod == null) {
                info("GMM.setGamePaused(boolean) not found");
                return;
            }
            pauseMethod.invoke(gmm, paused);
            info("GMM setGamePaused(" + paused + ") ok");
        } catch (Throwable t) {
            error("setGamePaused failed", t);
        }
    }

    private static String status() {
        try {
            Class<?> engineClass = loadGameEngineClass();
            Object engine = getEngine(engineClass);
            if (engine == null) {
                return "engine=null";
            }
            int tick = -1;
            try {
                Field tickField = field(engineClass, "bx");
                tick = tickField == null ? -1 : tickField.getInt(engine);
            } catch (Throwable ignored) {
                // tick field is optional
            }
            Object replayEngine = replayEngine(engine);
            boolean playing = false;
            boolean done = false;
            float speed = 1.0f;
            if (replayEngine != null) {
                Field playingField = field(replayEngine.getClass(), "P");
                Field doneField = field(replayEngine.getClass(), "s");
                playing = playingField != null && playingField.getBoolean(replayEngine);
                done = doneField != null && doneField.getBoolean(replayEngine);
            }
            Field speedField = field(engineClass, "bt");
            if (speedField != null) {
                speed = speedField.getFloat(engine);
            }
            String teamId = "null";
            try {
                Field localTeamField = field(engineClass, "bs");
                Object localTeam = localTeamField == null ? null : localTeamField.get(engine);
                if (localTeam != null) {
                    Field idField = field(localTeam.getClass(), "k");
                    teamId = idField == null
                            ? localTeam.getClass().getSimpleName()
                            : String.valueOf(idField.getInt(localTeam));
                }
            } catch (Throwable ignored) {
                // keep "null"
            }
            return "tick=" + tick
                    + " replayEngine=" + (replayEngine != null)
                    + " replayPlaying=" + playing
                    + " replayDone=" + done
                    + " gameSpeed=" + speed
                    + " bsTeam=" + teamId
                    + " map=" + field(engineClass, "bL").get(engine);
        } catch (Throwable t) {
            return "status error: " + t;
        }
    }

    // --------------------------------------------------------------- reflection

    private static Class<?> loadGameEngineClass() {
        try {
            return Class.forName(GAME_ENGINE_CLASS);
        } catch (Throwable t) {
            error("GameEngine class missing", t);
            return null;
        }
    }

    private static Object getEngine(Class<?> engineClass) {
        try {
            return engineClass.getMethod("B", new Class[0]).invoke(null, new Object[0]);
        } catch (Throwable t) {
            error("GameEngine.B() failed", t);
            return null;
        }
    }

    /** Find the ReplayEngine instance held by the GameEngine (declared field of that type). */
    private static Object replayEngine(Object engine) {
        try {
            ArrayList<Field> candidates = new ArrayList<Field>();
            for (Class<?> clazz = engine.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
                for (Field field : clazz.getDeclaredFields()) {
                    if (!field.getType().getName().equals(REPLAY_ENGINE_CLASS)) {
                        continue;
                    }
                    candidates.add(field);
                }
            }
            for (Field field : candidates) {
                field.setAccessible(true);
                Object value = field.get(engine);
                if (value == null) {
                    continue;
                }
                return value;
            }
            if (!candidates.isEmpty()) {
                Field first = candidates.get(0);
                first.setAccessible(true);
                return first.get(engine);
            }
        } catch (Throwable t) {
            error("replayEngine lookup failed", t);
        }
        return null;
    }

    private static Field field(Class<?> clazz, String name) {
        try {
            Field field = clazz.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method findMethod(Class<?> clazz, String name, Class<?>... params) {
        try {
            Method method = clazz.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable t) {
            for (Method method : clazz.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != params.length) {
                    continue;
                }
                method.setAccessible(true);
                return method;
            }
            return null;
        }
    }

    // -------------------------------------------------------------------- util

    private static synchronized void info(String message) {
        log.println("[rw2-replay] " + message);
    }

    private static synchronized void error(String message, Throwable t) {
        log.println("[rw2-replay][ERR] " + message + ": " + t);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    // ------------------------------------------------------------------ client

    private static final class Client implements Runnable {
        private final Socket socket;

        Client(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), "UTF-8"));
                OutputStream out = socket.getOutputStream();
                String line;
                while ((line = reader.readLine()) != null) {
                    String cmd = Json.str(line, "cmd");
                    if ("loadReplay".equals(cmd)) {
                        String path = Json.str(line, "path");
                        double speed = Json.doubleVal(line, "speed", -1.0);
                        if (speed > 0.0) {
                            pendingSpeed = speed;
                        }
                        targetTeamId = Json.intVal(line, "team", -1);
                        loadInProgress = true;
                        reply(out, "scheduled", "loadReplay", null);
                        scheduleLoad(path);
                    } else if ("speed".equals(cmd)) {
                        double speed = Json.doubleVal(line, "speed", 1.0);
                        pendingSpeed = speed;
                        scheduleSpeed(speed);
                        reply(out, "scheduled", "speed", "speed=" + speed);
                    } else if ("status".equals(cmd)) {
                        reply(out, "ok", "status", status());
                    } else if ("teams".equals(cmd)) {
                        reply(out, "ok", "teams", teamsInfo());
                    } else if ("setTeam".equals(cmd)) {
                        int id = Json.intVal(line, "id", -1);
                        targetTeamId = id;
                        reply(out, "scheduled", "setTeam", "id=" + id);
                        scheduleSetTeam(id);
                    } else if ("quit".equals(cmd)) {
                        break;
                    } else {
                        reply(out, "error", cmd == null ? "?" : cmd, "unknown cmd");
                    }
                }
            } catch (Throwable t) {
                error("client loop", t);
            } finally {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                    // closing anyway
                }
            }
        }
    }

    /** Minimal JSON field helpers (single-line flat objects only). */
    static final class Json {
        private Json() {
        }

        static String str(String line, String key) {
            String keyToken = "\"" + key + "\"";
            int keyPos = line.indexOf(keyToken);
            if (keyPos < 0) {
                return null;
            }
            int colon = line.indexOf(':', keyPos + keyToken.length());
            if (colon < 0) {
                return null;
            }
            int quote = line.indexOf('"', colon + 1);
            if (quote < 0) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = quote + 1; i < line.length(); ++i) {
                char c = line.charAt(i);
                if (c == '\\' && i + 1 < line.length()) {
                    char next = line.charAt(++i);
                    if (next == 'n') {
                        sb.append('\n');
                        continue;
                    }
                    if (next == 'r') {
                        sb.append('\r');
                        continue;
                    }
                    if (next == 't') {
                        sb.append('\t');
                        continue;
                    }
                    if (next == 'u' && i + 4 < line.length()) {
                        sb.append((char) Integer.parseInt(line.substring(i + 1, i + 5), 16));
                        i += 4;
                        continue;
                    }
                    sb.append(next);
                    continue;
                }
                if (c == '"') {
                    break;
                }
                sb.append(c);
            }
            return sb.toString();
        }

        static double doubleVal(String line, String key, double fallback) {
            Matcher matcher = Pattern.compile(
                    "\"" + key + "\"\\s*:\\s*(-?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?)").matcher(line);
            if (!matcher.find()) {
                return fallback;
            }
            try {
                return Double.parseDouble(matcher.group(1));
            } catch (Throwable t) {
                return fallback;
            }
        }

        static int intVal(String line, String key, int fallback) {
            String asString = str(line, key);
            if (asString == null) {
                String keyToken = "\"" + key + "\"";
                int keyPos = line.indexOf(keyToken);
                if (keyPos < 0) {
                    return fallback;
                }
                int colon = line.indexOf(':', keyPos + keyToken.length());
                if (colon < 0) {
                    return fallback;
                }
                int start;
                for (start = colon + 1;
                     start < line.length() && !Character.isDigit(line.charAt(start)) && line.charAt(start) != '-';
                     ++start) {
                    // skip whitespace / separators
                }
                int end;
                for (end = start;
                     end < line.length() && (Character.isDigit(line.charAt(end)) || line.charAt(end) == '-');
                     ++end) {
                    // scan number
                }
                try {
                    return Integer.parseInt(line.substring(start, end));
                } catch (Throwable t) {
                    return fallback;
                }
            }
            try {
                return Integer.parseInt(asString.trim());
            } catch (Throwable t) {
                return fallback;
            }
        }
    }
}
