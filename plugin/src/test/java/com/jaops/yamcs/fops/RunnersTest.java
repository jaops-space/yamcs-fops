package com.jaops.yamcs.fops;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

class RunnersTest {
    final Runners runners = new Runners(null, null);
    final EmbeddedChannel channel = new EmbeddedChannel();
    final RunnerConnection c = new RunnerConnection(runners, "runner", channel);

    /** The request the plugin sent the runner. */
    JsonObject sent() throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            channel.runPendingTasks();
            TextWebSocketFrame f = channel.readOutbound();
            if (f != null) {
                try {
                    return JsonParser.parseString(f.text()).getAsJsonObject();
                } finally {
                    f.release();
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("nothing sent");
    }

    void answer(String json) {
        runners.message(c, JsonParser.parseString(json).getAsJsonObject());
    }

    CompletableFuture<Map<String, byte[]>> generate() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return runners.mdbGen("simulator", "mdb", 5000);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    static String message(ExecutionException e) {
        return e.getCause().getCause().getMessage();
    }

    @Test
    void noRunnerNoGeneration() {
        assertFalse(runners.connected());
        var e = assertThrows(IOException.class, () -> runners.mdbGen("simulator", "mdb", 100));
        assertTrue(e.getMessage().contains("no runner"));
    }

    @Test
    void theRunnersFilesMakeThePackage() throws Exception {
        runners.connected(c);
        var f = generate();
        var req = sent();
        assertEquals("mdb-gen", req.get("type").getAsString());
        assertEquals("simulator", req.get("instance").getAsString());
        assertEquals("mdb", req.get("package").getAsString());
        var n = req.get("req").getAsLong();
        answer("{\"type\":\"mdb-file\",\"req\":" + n + ",\"name\":\"__init__.py\",\"data\":\"FINGERPRINT = 'a'\\n\"}");
        answer("{\"type\":\"mdb-file\",\"req\":" + n + ",\"name\":\"SIM/tm.py\",\"data\":\"x = 'é\"}");
        answer("{\"type\":\"mdb-file\",\"req\":" + n + ",\"name\":\"SIM/tm.py\",\"data\":\"'\\n\"}");
        answer("{\"type\":\"mdb-file\",\"req\":" + (n + 1) + ",\"name\":\"other.py\",\"data\":\"\"}");
        answer("{\"type\":\"mdb-generated\",\"req\":" + n + ",\"files\":2}");
        var files = f.get(5, TimeUnit.SECONDS);
        assertEquals(2, files.size());
        assertArrayEquals("x = 'é'\n".getBytes(StandardCharsets.UTF_8), files.get("SIM/tm.py"));
        assertArrayEquals("FINGERPRINT = 'a'\n".getBytes(StandardCharsets.UTF_8), files.get("__init__.py"));
    }

    @Test
    void theRunnersErrorFailsTheGeneration() throws Exception {
        runners.connected(c);
        var f = generate();
        var n = sent().get("req").getAsLong();
        answer("{\"type\":\"mdb-generated\",\"req\":" + n + ",\"error\":\"fops mdb-gen failed\"}");
        var e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertTrue(message(e).contains("fops mdb-gen failed"), message(e));
    }

    @Test
    void aNameOutsideThePackageFailsTheGeneration() throws Exception {
        runners.connected(c);
        var f = generate();
        var n = sent().get("req").getAsLong();
        answer("{\"type\":\"mdb-file\",\"req\":" + n + ",\"name\":\"../evil.py\",\"data\":\"\"}");
        answer("{\"type\":\"mdb-generated\",\"req\":" + n + ",\"files\":1}");
        var e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertTrue(message(e).contains("bad file name"), message(e));
    }

    @Test
    void aMissingFileFailsTheGeneration() throws Exception {
        runners.connected(c);
        var f = generate();
        var n = sent().get("req").getAsLong();
        answer("{\"type\":\"mdb-file\",\"req\":" + n + ",\"name\":\"__init__.py\",\"data\":\"\"}");
        answer("{\"type\":\"mdb-generated\",\"req\":" + n + ",\"files\":2}");
        var e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertTrue(message(e).contains("1 files of 2"), message(e));
    }

    @Test
    void aDisconnectionFailsTheGeneration() throws Exception {
        runners.connected(c);
        var f = generate();
        sent();
        runners.disconnected(c);
        var e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertTrue(message(e).contains("disconnected"), message(e));
    }

    @Test
    void aConnectingRunnerIsAnnounced() {
        var seen = new RunnerConnection[1];
        runners.onConnect = r -> seen[0] = r;
        runners.connected(c);
        assertEquals(c, seen[0]);
    }

    @Test
    void validNames() {
        assertTrue(Runners.validName("__init__.py"));
        assertTrue(Runners.validName("SIM/sub/tm.py"));
        for (var bad : new String[] { "", "/x.py", "a/../x.py", "./x.py", "a//x.py", "a\\x.py", "a/" }) {
            assertFalse(Runners.validName(bad), bad);
        }
    }
}
