import com.particlesdevs.photoncamera.util.CrawWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/** Compare the direct still writer to the established Bayer16 encoder byte for byte. */
public final class BurstWriterSmoke {
    public static void main(String[] args) throws Exception {
        String actual = args[0] + "/still.craw", expected = args[0] + "/expected.craw";
        ByteBuffer raw = ByteBuffer.allocateDirect(32 * 24 * 2).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer encoded = ByteBuffer.allocateDirect(raw.capacity() * 2 + 4096);
        try (CrawWriter burst = CrawWriter.open(actual, "{\"photon_burst_version\":1}", 0, 0);
             CrawWriter reference = CrawWriter.open(expected, "{\"photon_burst_version\":1}", 0, 0)) {
            for (int i = 0; i < 3; i++) {
                for (int k = 0; k < 32 * 24; k++) raw.putShort(k * 2, (short) (k * (31 + i) + 32768));
                String metadata = "{\"sensor_timestamp_ns\":" + (1000 - i) + "}";
                burst.writeRaw16Frame(raw, 32, 24, 2, i, metadata);
                int n = CrawWriter.encode(raw, 32, 24, 64, false, 0, 24, false, 2, 1, encoded);
                reference.writeFrame(encoded, n, i, metadata);
            }
            try {
                raw.limit(raw.capacity() - 1);
                burst.writeRaw16Frame(raw, 32, 24, 0, 3, "{}");
                throw new AssertionError("truncated plane accepted");
            } catch (IOException expectedError) { }
            if (burst.frameCount() != 3) throw new AssertionError("wrong frame count");
        }
        if (!Arrays.equals(Files.readAllBytes(Paths.get(actual)), Files.readAllBytes(Paths.get(expected))))
            throw new AssertionError("still writer differs from reference");
        System.out.println("CRAW still JNI: 3 Bayer16 frames match reference byte-for-byte; bounds checked");
    }
}
