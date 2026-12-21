package com.jaops.yamcs.fops;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.yamcs.YamcsServer;
import org.yamcs.buckets.Bucket;
import org.yamcs.http.HttpServer;
import org.yamcs.http.api.XtceToGpbAssembler;
import org.yamcs.http.api.XtceToGpbAssembler.DetailLevel;
import org.yamcs.logging.Log;
import org.yamcs.mdb.MdbFactory;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageOrBuilder;

/**
 * The package generated from the MDB of an instance ({@code mdbPackage}, {@code fops mdb-gen}) in its procedure
 * bucket, regenerated when its instance starts if the MDB changed: the MDB's parameters and commands, as the
 * {@code /api/mdb} listings give them to a user who may see all, go to {@code fops mdb-gen --mdb}, which writes the
 * package in a temporary directory, and the package replaces the bucket's if their fingerprints differ.
 * <p>
 * With remote workers {@code fops} is not on this host: a runner generates the package (it reads the listings from
 * {@code fops-runner/mdb/<instance>} and sends the files back). Without a runner, the package waits for the first one
 * to connect; a runner connecting again does not regenerate a package made from the same listings.
 */
final class MdbPackage {
    private static final Log log = new Log(MdbPackage.class);
    static final long TIMEOUT_S = 120;
    static final String CONTENT_TYPE = "text/x-python";
    private static final Pattern FINGERPRINT = Pattern.compile("(?m)^FINGERPRINT = '([^']*)'");

    private final Executions executions;
    /** Remote workers: the SHA-256 of the listings the bucket's package was last made from, by instance. */
    private final Map<String, String> made = new ConcurrentHashMap<>();

    MdbPackage(Executions executions) {
        this.executions = executions;
    }

    /** Brings the package of an instance up to date; problems are logged. */
    synchronized void update(String instance) {
        var config = executions.config;
        var ic = config.instances.get(instance);
        if (ic == null || ic.mdbPackage == null) {
            return;
        }
        if (executions.runners != null) {
            updateRemote(instance, ic);
            return;
        }
        Path tmp = null;
        try {
            tmp = Files.createTempDirectory(config.dataDir, "mdb-gen");
            var mdbFile = tmp.resolve("mdb.json");
            Files.writeString(mdbFile, listings(instance), StandardCharsets.UTF_8);
            var out = tmp.resolve("out");
            var output = tmp.resolve("output.txt");
            var pb = new ProcessBuilder(config.executable, "mdb-gen", "--mdb", mdbFile.toString(), "--instance",
                    instance, "--out", out.toString(), "--package", ic.mdbPackage).directory(tmp.toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
            if (config.python != null) {
                pb.environment().put("FOPS_PYTHON", config.python);
            }
            var p = pb.start();
            if (!p.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("fops mdb-gen {}: timed out", instance);
                return;
            }
            if (p.exitValue() != 0) {
                log.warn("fops mdb-gen {} failed (exit {}): {}", instance, p.exitValue(),
                        Files.readString(output, StandardCharsets.UTF_8).strip());
                return;
            }
            if (replace(instance, Buckets.get(ic.procedureBucket), ic.mdbPackage, read(out.resolve(ic.mdbPackage)))) {
                executions.procedures.get(instance).invalidate();
            }
        } catch (IOException | RuntimeException e) {
            log.warn("fops: cannot regenerate the {} package of {}: {}", ic.mdbPackage, instance, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (tmp != null) {
                delete(tmp);
            }
        }
    }

    /** fops is not on this host: a runner generates the package. */
    private void updateRemote(String instance, FopsConfig.InstanceConfig ic) {
        var runners = executions.runners;
        if (!runners.connected()) {
            log.info("fops: the {} package of {} waits for a runner", ic.mdbPackage, instance);
            return;
        }
        try {
            var hash = sha256(listings(instance));
            var b = Buckets.get(ic.procedureBucket);
            if (hash.equals(made.get(instance)) && Buckets.read(b, ic.mdbPackage + "/__init__.py") != null) {
                return; // made from these listings already
            }
            var files = runners.mdbGen(instance, ic.mdbPackage, (TIMEOUT_S + 30) * 1000);
            if (replace(instance, b, ic.mdbPackage, files)) {
                executions.procedures.get(instance).invalidate();
            }
            made.put(instance, hash);
        } catch (IOException | RuntimeException e) {
            log.warn("fops: cannot regenerate the {} package of {} on a runner: {}", ic.mdbPackage, instance,
                    e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {"parameters": [...], "commands": [...]}: what the detailed /api/mdb listings give, unfiltered. */
    static String listings(String instance) throws InvalidProtocolBufferException {
        var mdb = MdbFactory.getInstance(instance);
        var printer = YamcsServer.getServer().getGlobalService(HttpServer.class).getJsonPrinter();
        var params = mdb.getParameters().stream().map(p -> XtceToGpbAssembler.toParameterInfo(p, DetailLevel.FULL))
                .toList();
        var commands = mdb.getMetaCommands().stream()
                .map(c -> XtceToGpbAssembler.toCommandInfo(c, DetailLevel.FULL)).toList();
        return "{\"parameters\": " + array(printer, params) + ", \"commands\": " + array(printer, commands) + "}";
    }

    private static String array(com.google.protobuf.util.JsonFormat.Printer printer,
            List<? extends MessageOrBuilder> messages) throws InvalidProtocolBufferException {
        var sb = new StringBuilder("[");
        for (var m : messages) {
            if (sb.length() > 1) {
                sb.append(", ");
            }
            sb.append(printer.print(m));
        }
        return sb.append("]").toString();
    }

    /** The files of a generated package directory, by path in the package. */
    private static Map<String, byte[]> read(Path generated) throws IOException {
        var files = new HashMap<String, byte[]>();
        try (var walk = Files.walk(generated)) {
            for (var f : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(f) && !f.toString().contains("__pycache__")) {
                    files.put(generated.relativize(f).toString().replace(java.io.File.separatorChar, '/'),
                            Files.readAllBytes(f));
                }
            }
        }
        return files;
    }

    /**
     * Puts the generated package (its files by path in the package) in the bucket unless the bucket has it with the
     * same fingerprint, removing the package's other files; whether it did.
     */
    static boolean replace(String instance, Bucket b, String pkg, Map<String, byte[]> generated) throws IOException {
        var init = pkg + "/__init__.py";
        var rootInit = generated.get("__init__.py");
        if (rootInit == null) {
            throw new IOException("the generated package has no __init__.py");
        }
        var fingerprint = fingerprint(rootInit);
        var old = Buckets.read(b, init);
        var oldFingerprint = old == null ? null : fingerprint(old);
        if (fingerprint != null && fingerprint.equals(oldFingerprint)) {
            log.info("fops: the {} package of {} is up to date (MDB fingerprint {})", pkg, instance, fingerprint);
            return false;
        }
        var files = new HashMap<String, byte[]>();
        generated.forEach((k, v) -> files.put(pkg + "/" + k, v));
        // the root __init__.py, with the fingerprint, last: a package left incomplete is regenerated next time
        for (var e : files.entrySet()) {
            if (!e.getKey().equals(init)) {
                Buckets.write(b, e.getKey(), CONTENT_TYPE, e.getValue());
            }
        }
        for (var o : Buckets.list(b)) {
            var name = o.name();
            if (name.startsWith(pkg + "/") && !files.containsKey(name) && !name.contains("__pycache__/")
                    && !name.endsWith("/")) {
                Buckets.delete(b, name);
            }
        }
        Buckets.write(b, init, CONTENT_TYPE, files.get(init));
        log.info("fops: the {} package of {} regenerated from its MDB ({} files, fingerprint {} -> {})", pkg,
                instance, files.size(), oldFingerprint == null ? "none" : oldFingerprint, fingerprint);
        return true;
    }

    static String fingerprint(byte[] init) {
        var m = FINGERPRINT.matcher(new String(init, StandardCharsets.UTF_8));
        return m.find() ? m.group(1) : null;
    }

    private static void delete(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            log.warn("Could not delete {}: {}", dir, e.getMessage());
        }
    }
}
