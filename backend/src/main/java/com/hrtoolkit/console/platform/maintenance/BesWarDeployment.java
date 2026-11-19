package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/** Redeploys one registered BES standalone application through the local vendor client. */
public final class BesWarDeployment {
    private static final String HR_CONTEXT = "/longshine";
    private final Path archive;
    private final Path home;
    private final Path javaHome;
    private final Path passwordFile;
    private final Path launcher;
    private final String username;
    private final String application;
    private final int adminPort;
    private final Duration timeout;
    private final BooleanSupplier instanceVerified;
    private final SystemdMiddlewareControl.CommandRunner runner;

    public BesWarDeployment(Path archive, Path javaHome, Path passwordFile, String username, int adminPort,
                            int appPort, Duration timeout, SystemdMiddlewareControl service) throws IOException {
        this(archive, javaHome, passwordFile, username, adminPort, appPort, timeout, service, null, null);
    }

    BesWarDeployment(Path archive, Path javaHome, Path passwordFile, String username, int adminPort, int appPort,
                     Duration timeout, SystemdMiddlewareControl service, BooleanSupplier instanceVerified,
                     SystemdMiddlewareControl.CommandRunner runner) throws IOException {
        Path internal = archive.getParent();
        Path deployments = internal == null ? null : internal.getParent();
        String name = archive.getFileName().toString();
        if (deployments == null || deployments.getParent() == null || !archive.isAbsolute()
                || !archive.equals(archive.normalize()) || !"__internal".equals(internal.getFileName().toString())
                || !"deployments".equals(deployments.getFileName().toString())
                || !name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,126}[.]war")
                || !username.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,126}")
                || adminPort < 1 || adminPort > 65535 || appPort < 1 || appPort > 65535 || appPort == adminPort
                || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IOException("Invalid local BES standalone deployment binding");
        }
        this.home = deployments.getParent();
        this.archive = archive;
        this.application = name.substring(0, name.length() - 4);
        this.username = username;
        this.adminPort = adminPort;
        this.javaHome = javaHome;
        this.passwordFile = passwordFile;
        this.launcher = home.resolve("bin/iastool");
        this.timeout = timeout;
        this.instanceVerified = instanceVerified == null
                ? () -> service.ownsBesListeners(home.resolve("conf/.pid"), adminPort, appPort) : instanceVerified;
        this.runner = runner == null ? this::runClient : runner;
        if (!passwordFile.startsWith(home.resolve("conf")) || !canonicalFile(passwordFile)
                || !javaHome.isAbsolute() || !javaHome.equals(javaHome.toRealPath())
                || (runner == null && (!canonicalFile(launcher) || !Files.isExecutable(launcher)
                || !Files.isExecutable(javaHome.resolve("bin/java"))))) {
            throw new IOException("Invalid BES local launcher, credential file or Java home");
        }
    }

    boolean usesArchive(Path target) { return archive.equals(target); }

    boolean allowsHistory(Path history) { return !history.startsWith(home.resolve("deployments")); }

    boolean verified() throws IOException {
        return canonicalFile(archive) && canonicalFile(passwordFile) && registeredApplication()
                && instanceVerified.getAsBoolean();
    }

    boolean redeploy(Path staged) throws IOException, InterruptedException {
        List<String> arguments = Arrays.asList(launcher.toString(), "--host", "127.0.0.1",
                "--port", Integer.toString(adminPort), "--user", username, "--passwordfile", passwordFile.toString(),
                "deploy", "--name", application, "--contextroot", HR_CONTEXT, "--redeploy", "true", staged.toString());
        Integer exit = runner.run(arguments, timeout);
        return exit != null && exit == 0;
    }

    boolean archiveMatches(Path candidate) throws IOException {
        return canonicalFile(archive) && Files.size(archive) == Files.size(candidate)
                && Arrays.equals(digest(archive), digest(candidate));
    }

    private boolean registeredApplication() throws IOException {
        Path config = home.resolve("conf/server.config");
        if (!canonicalFile(config) || Files.size(config) > 4 * 1024 * 1024) return false;
        try (InputStream input = Files.newInputStream(config)) {
            DocumentBuilderFactory parser = DocumentBuilderFactory.newInstance();
            parser.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            NodeList applications = parser.newDocumentBuilder().parse(input).getElementsByTagName("web-module");
            int matches = 0;
            for (int index = 0; index < applications.getLength(); index++) {
                Element app = (Element) applications.item(index);
                if (!application.equals(app.getAttribute("name"))
                        || !"applications".equals(app.getParentNode().getNodeName())) continue;
                String location = app.getAttribute("location");
                String relative = "deployments/" + application;
                if (!HR_CONTEXT.equals(app.getAttribute("context-root")) || !(location.equals(home.resolve(relative).toString())
                        || location.equals("${com.bes.installRoot}/" + relative))) return false;
                matches++;
            }
            return matches == 1;
        } catch (ParserConfigurationException | SAXException invalid) {
            throw new IOException("Cannot verify registered BES application", invalid);
        }
    }

    private static boolean canonicalFile(Path file) throws IOException {
        return file.isAbsolute() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && file.equals(file.toRealPath());
    }

    private static byte[] digest(Path file) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream input = new DigestInputStream(Files.newInputStream(file), sha)) {
                byte[] buffer = new byte[64 * 1024];
                while (input.read(buffer) != -1) { /* stream the package into the digest */ }
            }
            return sha.digest();
        } catch (NoSuchAlgorithmException unsupported) {
            throw new IllegalStateException("Missing SHA-256", unsupported);
        }
    }

    private Integer runClient(List<String> command, Duration limit) throws IOException, InterruptedException {
        if (!canonicalFile(launcher) || !Files.isExecutable(launcher)) throw new IOException("Invalid BES launcher");
        java.io.File nullDevice = Paths.get("/dev/null").toFile();
        ProcessBuilder builder = new ProcessBuilder(command).directory(home.resolve("bin").toFile())
                .redirectInput(nullDevice).redirectOutput(nullDevice).redirectError(nullDevice);
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("JAVA_HOME", javaHome.toString());
        builder.environment().put("BES_ROOT", home.toString());
        builder.environment().put("BES_BASE", home.toString());
        Process client = builder.start();
        try {
            return client.waitFor(limit.toNanos(), TimeUnit.NANOSECONDS) ? client.exitValue() : null;
        } finally {
            if (client.isAlive()) client.destroyForcibly();
        }
    }
}
