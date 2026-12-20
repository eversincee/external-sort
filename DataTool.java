import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static java.nio.file.StandardOpenOption.*;

public final class DataTool {
    private static final int BUFFER = 64 * 1024;

    public static void main(String[] args) {
        try {
            if (args.length == 4 && args[0].equals("generate")) {
                generate(Path.of(args[1]), Long.parseLong(args[2]),
                        Long.parseLong(args[3]));
            } else if (args.length == 3 && args[0].equals("verify")) {
                Summary input = scan(Path.of(args[1]), false);
                Summary output = scan(Path.of(args[2]), true);
                if (!input.equals(output)) {
                    throw new IOException("Count or checksum mismatch");
                }
                System.out.println("OK records=" + output.count);
            } else {
                throw new IllegalArgumentException(
                        "DataTool generate file count seed | "
                        + "DataTool verify input output");
            }
        } catch (IOException | IllegalArgumentException error) {
            System.err.println("Error: " + error.getMessage());
            System.exit(1);
        }
    }

    private static void generate(Path path, long count, long seed)
            throws IOException {
        if (count < 0) throw new IllegalArgumentException("Negative count");
        Random random = new Random(seed);
        try (FileChannel channel = FileChannel.open(path, CREATE_NEW, WRITE)) {
            var out = new ExternalSort.Output(channel,
                    ByteBuffer.allocateDirect(BUFFER), new ExternalSort.Stats());
            for (long i = 0; i < count; i++) out.put(random.nextLong());
            out.flush();
        }
    }

    private static Summary scan(Path path, boolean verifyOrder)
            throws IOException {
        long size = Files.size(path);
        if (size % Long.BYTES != 0) {
            throw new IOException("Incomplete record: " + path);
        }
        long count = size / Long.BYTES;
        long sum = 0;
        long mixed = 0;
        long previous = Long.MIN_VALUE;
        try (FileChannel channel = FileChannel.open(path, READ)) {
            var in = new ExternalSort.Input(channel,
                    ByteBuffer.allocateDirect(BUFFER), new ExternalSort.Stats());
            for (long i = 0; i < count; i++) {
                long value = in.take();
                if (verifyOrder && value < previous) {
                    throw new IOException("Out of order at record " + i);
                }
                previous = value;
                sum += value;
                mixed += mix(value);
            }
        }
        return new Summary(count, sum, mixed);
    }

    private static long mix(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    private record Summary(long count, long sum, long mixed) {}
}
