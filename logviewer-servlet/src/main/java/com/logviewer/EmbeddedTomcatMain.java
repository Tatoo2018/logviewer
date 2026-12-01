package com.logviewer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.ContextConfig;
import org.apache.catalina.startup.Tomcat;

public class EmbeddedTomcatMain {

    private static final int DEFAULT_PORT = 8080;
    private static final Logger LOGGER = Logger.getLogger(EmbeddedTomcatMain.class.getName());

    public record ServerConfig(int port) {}

    public static void main(String[] args) throws Exception {
        ServerConfig config = resolveConfig(args);
        startServer(config);
    }

    public static ServerConfig resolveConfig(String[] args) {
        int port = resolvePort(args);
        return new ServerConfig(port);
    }

    private static int resolvePort(String[] args) {
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg == null) {
                    continue;
                }
                if (arg.startsWith("--port=")) {
                    return parsePortOrThrow(arg.substring("--port=".length()));
                }
                if ("--port".equals(arg) && i + 1 < args.length) {
                    return parsePortOrThrow(args[++i]);
                }
            }
        }

        String propPort = System.getProperty("logviewer.port");
        if (propPort != null && !propPort.isBlank()) {
            return parsePortOrThrow(propPort);
        }

        String envPort = System.getenv("LOGVIEWER_PORT");
        if (envPort != null && !envPort.isBlank()) {
            return parsePortOrThrow(envPort);
        }

        return DEFAULT_PORT;
    }

    private static int parsePortOrThrow(String raw) {
        try {
            int port = Integer.parseInt(raw.trim());
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Port out of range (1..65535): " + raw);
            }
            return port;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port: " + raw, e);
        }
    }

    private static void startServer(ServerConfig config) throws IOException, LifecycleException {
        LOGGER.log(Level.INFO, "Starting EmbeddedTomcatMain");
        Tomcat tomcat = new Tomcat();
        tomcat.setPort(config.port());
        tomcat.getConnector();

        Path docBase = resolveWebAppDir();

        Context ctx = tomcat.addContext("", docBase.toFile().getAbsolutePath());
        ctx.addWelcomeFile("index.html");
        Tomcat.addServlet(ctx, "default", new org.apache.catalina.servlets.DefaultServlet());
        ctx.addServletMappingDecoded("/", "default");
        ctx.addLifecycleListener(new ContextConfig());

        tomcat.start();
        LOGGER.log(
                Level.INFO,
                "Tomcat started port = " + tomcat.getConnector().getLocalPort()
                        + ", docBase = " + docBase
        );
        logServletMappings(tomcat, ctx);

        tomcat.getServer().await();
    }

    private static Path resolveWebAppDir() throws IOException {
        List<Path> candidates = List.of(
                Path.of("src/main/webapp"),
                Path.of("logviewer-servlet/src/main/webapp")
        );
        for (Path dir : candidates) {
            if (Files.isRegularFile(dir.resolve("index.html"))
                    && Files.isRegularFile(dir.resolve("WEB-INF/web.xml"))) {
                return dir.toAbsolutePath().normalize();
            }
        }
        throw new IOException(
                "index.html or WEB-INF/web.xml not found in webapp directories: " + candidates
        );
    }

    private static void logServletMappings(Tomcat tomcat, Context ctx) {
        int actualPort = tomcat.getConnector().getLocalPort();
        String contextPath = ctx.getPath();

        String[] mappings = ctx.findServletMappings();
        if (mappings == null || mappings.length == 0) {
            LOGGER.info("No servlet mappings registered.");
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Registered servlet mappings (port=").append(actualPort).append("):");
        for (String pattern : mappings) {
            String servletName = ctx.findServletMapping(pattern);
            String fullPath = contextPath + (pattern.startsWith("/") ? pattern : "/" + pattern);
            sb.append("\n  ").append(pattern)
                    .append(" -> servletName=").append(servletName)
                    .append(" (http://localhost:").append(actualPort).append(fullPath).append(")");
        }
        LOGGER.info(sb.toString());
    }
}