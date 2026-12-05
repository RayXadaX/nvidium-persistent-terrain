package io.github.nvidiumterraincache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Read-only CPU benchmark over real sections from the legacy cache. */
public final class CompressionBenchmark {
    public static void main(String[] args) throws IOException {
        var samples = new ArrayList<byte[]>();
        long rawBytes = 0;
        try (var files = Files.walk(Path.of(args[0]))) {
            var regions = files.filter(path -> path.getFileName().toString().endsWith(".ntc")).sorted().toList();
            for (Path region : regions) {
                try (var zip = new ZipFile(region.toFile())) {
                    var entries = zip.entries();
                    while (entries.hasMoreElements() && rawBytes < 24 * 1024 * 1024) {
                        var entry = entries.nextElement();
                        try (var input = new InflaterInputStream(zip.getInputStream(entry))) {
                            byte[] sample = input.readNBytes(MeshCompression.MAX_RAW_BYTES + 1);
                            if (sample.length <= MeshCompression.MAX_RAW_BYTES) {
                                samples.add(sample);
                                rawBytes += sample.length;
                            }
                        }
                    }
                } catch (ZipException ignored) {
                    // Regions already converted to the new format are excluded from this comparison.
                }
                if (rawBytes >= 24 * 1024 * 1024) break;
            }
        }
        if (samples.isEmpty()) throw new IOException("No legacy cache sections found");
        System.out.printf(Locale.ROOT, "Samples: %d sections, %.2f MiB raw%n", samples.size(), mib(rawBytes));
        for (int codec : new int[]{MeshCompression.DEFLATE, MeshCompression.LZ4}) {
            var packed = new ArrayList<byte[]>(samples.size());
            long[] encode = new long[5];
            long[] decode = new long[5];
            long diskBytes = 0;
            for (int round = -2; round < 5; round++) {
                packed.clear();
                long start = System.nanoTime();
                for (byte[] sample : samples) packed.add(MeshCompression.encode(sample, codec));
                long encoded = System.nanoTime() - start;

                start = System.nanoTime();
                for (int i = 0; i < samples.size(); i++) {
                    byte[] raw = MeshCompression.decode(packed.get(i), samples.get(i).length, codec);
                    if (!Arrays.equals(raw, samples.get(i))) throw new IOException("Codec verification failed");
                }
                long decoded = System.nanoTime() - start;
                if (round >= 0) {
                    encode[round] = encoded;
                    decode[round] = decoded;
                }
                diskBytes = packed.stream().mapToLong(payload -> payload.length).sum();
            }
            Arrays.sort(encode);
            Arrays.sort(decode);
            System.out.printf(Locale.ROOT, "%s: %.2f MiB compressed, median encode %.1f ms, decode %.1f ms%n",
                    codec == MeshCompression.LZ4 ? "LZ4" : "DEFLATE", mib(diskBytes),
                    encode[2] / 1e6, decode[2] / 1e6);
        }
    }

    private static double mib(long bytes) {
        return bytes / (1024.0 * 1024);
    }
}
