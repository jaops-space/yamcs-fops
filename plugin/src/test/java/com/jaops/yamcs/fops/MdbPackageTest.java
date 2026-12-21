package com.jaops.yamcs.fops;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yamcs.buckets.FileSystemBucket;
import org.yamcs.utils.TimeEncoding;

/** The package a runner sent (or fops mdb-gen wrote) replacing the bucket's. */
class MdbPackageTest {
    @TempDir
    Path dir;

    @BeforeAll
    static void time() {
        TimeEncoding.setUp(); // the bucket's object times
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static Map<String, byte[]> pkg(String fingerprint, String system) {
        return Map.of("__init__.py", b("FINGERPRINT = '" + fingerprint + "'\n"), system + "/__init__.py", b(""),
                system + "/tm.py", b("x = 1\n"));
    }

    @Test
    void replacesThePackageWhenTheFingerprintChanges() throws IOException {
        var bucket = new FileSystemBucket("fops-procedures-simulator", dir);
        Buckets.write(bucket, "check.py", MdbPackage.CONTENT_TYPE, b("# a procedure\n"));

        assertTrue(MdbPackage.replace("simulator", bucket, "mdb", pkg("a", "OLD")));
        assertEquals("a", MdbPackage.fingerprint(Buckets.read(bucket, "mdb/__init__.py")));
        assertArrayEquals(b("x = 1\n"), Buckets.read(bucket, "mdb/OLD/tm.py"));

        // same fingerprint: left alone
        assertFalse(MdbPackage.replace("simulator", bucket, "mdb", pkg("a", "NEW")));
        assertNull(Buckets.read(bucket, "mdb/NEW/tm.py"));

        // another: the new files, the old ones gone, the procedures kept
        assertTrue(MdbPackage.replace("simulator", bucket, "mdb", pkg("b", "NEW")));
        assertEquals("b", MdbPackage.fingerprint(Buckets.read(bucket, "mdb/__init__.py")));
        assertArrayEquals(b("x = 1\n"), Buckets.read(bucket, "mdb/NEW/tm.py"));
        assertNull(Buckets.read(bucket, "mdb/OLD/tm.py"));
        assertArrayEquals(b("# a procedure\n"), Buckets.read(bucket, "check.py"));
    }

    @Test
    void aPackageWithoutItsInitIsRefused() throws IOException {
        var bucket = new FileSystemBucket("fops-procedures-simulator", dir);
        assertThrows(IOException.class,
                () -> MdbPackage.replace("simulator", bucket, "mdb", Map.of("SIM/tm.py", b(""))));
        assertTrue(Buckets.list(bucket).isEmpty());
    }
}
