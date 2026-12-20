import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.*;

public final class ExternalSort {
    static final int WORD = Long.BYTES;
    private static final int DEFAULT_CHUNK = 262_144;
    private static final int DEFAULT_BUFFER_KIB = 64;

    public static void main(String[] args) {
        try {
            if (args.length < 2 || args.length > 5) {
                throw new IllegalArgumentException(
                        "ExternalSort input output [chunk-records] "+
                        "[buffer-KiB] [temp-dir]");
            }
            Path input = Path.of(args[0]);
            Path output = Path.of(args[1]).toAbsolutePath().normalize();
            int chunk = args.length > 2
                    ? Integer.parseInt(args[2]) : DEFAULT_CHUNK;
            int kib = args.length > 3
                    ? Integer.parseInt(args[3]) : DEFAULT_BUFFER_KIB;
            if (chunk < 1 || kib < 1 || kib > 16_384) {
                throw new IllegalArgumentException(
                        "Expected chunk >= 1 and 1 <= buffer-KiB <= 16384");
            }
            Path temp = args.length > 4 ? Path.of(args[4]) : output.getParent();
            long start = System.nanoTime();
            Stats stats = sort(input, output, chunk, kib * 1024, temp);
            System.out.printf(Locale.ROOT,
                    "records=%d runs=%d dummy=%d phases=%d " + "read_bytes=%d "
                    + "written_bytes=%d seconds=%.3f%n",
                    stats.records, stats.runs, stats.dummy, stats.phases,
                    stats.read, stats.written, (System.nanoTime() - start) / 1e9);
        } catch (IOException | IllegalArgumentException error) {
            System.err.println("Error: " + error.getMessage());
            System.exit(1);
        }
    }

    private static Stats sort(Path input, Path output, int chunk, int bytes,
                              Path temp) throws IOException {
        if (!Files.isRegularFile(input)) {
            throw new IOException("Input must be a regular file");
        }
        if (input.toRealPath().equals(output) ||
                (Files.exists(output) && Files.isSameFile(input, output))) {
            throw new IOException("Input and output must be different files");
        }
        long size = Files.size(input);
        if (size % WORD != 0) {
            throw new IOException("Input size is not a multiple of eight");
        }

        Stats stats = new Stats();
        stats.records = size / WORD;
        stats.runs = stats.records == 0 ? 0 : 1 + (stats.records - 1) / chunk;
        try (Scratch stage = new Scratch(
                Files.createTempFile(output.getParent(), ".sort-", ".part"))) {
            if (stats.runs > 0) {
                try (Scratch work = new Scratch(
                        Files.createTempDirectory(temp, "polyphase-"))) {
                    Tape[] tapes = {new Tape(work.path.resolve("a.bin")),
                            new Tape(work.path.resolve("b.bin")),
                            new Tape(work.path.resolve("c.bin"))};
                    ByteBuffer[] buffers = {ByteBuffer.allocateDirect(bytes),
                            ByteBuffer.allocateDirect(bytes),
                            ByteBuffer.allocateDirect(bytes)};
                    plan(tapes[0], tapes[1], stats);
                    distribute(input, tapes, chunk, buffers, stats);
                    Tape result = mergePhases(tapes, buffers, stats);
                    export(result, stage.path, buffers, stats);
                }
            } else {
                try (FileChannel channel = FileChannel.open(stage.path, WRITE)) {
                    channel.force(false);
                }
            }
            Files.move(stage.path, output, ATOMIC_MOVE, REPLACE_EXISTING);
        }
        return stats;
    }

    private static void plan(Tape a, Tape b, Stats stats) {
        long left = 1;
        long right = 0;
        while (left + right < stats.runs) {
            long next = left + right;
            right = left;
            left = next;
        }
        a.pending = left;
        b.pending = right;
        a.dummy = left + right - stats.runs;
        stats.dummy = a.dummy;
    }

    private static void distribute(Path file, Tape[] tapes, int chunk,
                                   ByteBuffer[] buffers, Stats stats)
            throws IOException {
        long[] values = new long[(int) Math.min(chunk, stats.records)];
        long remaining = stats.records;
        try (FileChannel source = FileChannel.open(file, READ)) {
            Input input = new Input(source, buffers[0], stats);
            for (int i = 0; i < 2; i++) {
                Tape tape = tapes[i];
                try (FileChannel target = tape.openForWrite()) {
                    Output output = new Output(target, buffers[2], stats);
                    for (long run = tape.dummy; run < tape.pending; run++) {
                        int count = (int) Math.min(remaining, values.length);
                        for (int j = 0; j < count; j++) values[j] = input.take();
                        Arrays.sort(values, 0, count);
                        output.put(count);
                        for (int j = 0; j < count; j++) output.put(values[j]);
                        remaining -= count;
                    }
                    output.flush();
                }
            }
            if (input.offset() != source.size()) {
                throw new IOException("Input size changed");
            }
        }
    }

    private static Tape mergePhases(Tape[] tapes, ByteBuffer[] buffers,
                                    Stats stats) throws IOException {
        Tape a = tapes[0];
        Tape b = tapes[1];
        Tape c = tapes[2];
        while (a.pending + b.pending > 1) {
            long pairs = Math.min(a.pending, b.pending);
            try (FileChannel left = a.openForRead();
                 FileChannel right = b.openForRead();
                 FileChannel target = c.openForWrite()) {
                Input inA = new Input(left, buffers[0], stats);
                Input inB = new Input(right, buffers[1], stats);
                Output out = new Output(target, buffers[2], stats);
                for (long pair = 0; pair < pairs; pair++) {
                    long countA = a.nextLength(inA);
                    long countB = b.nextLength(inB);
                    out.put(countA + countB);
                    merge(inA, countA, inB, countB, out);
                }
                out.flush();
                a.offset = inA.offset();
                b.offset = inB.offset();
            }
            a.pending -= pairs;
            b.pending -= pairs;
            c.pending = pairs;
            c.offset = 0;
            stats.phases++;

            Tape empty = a.pending == 0 ? a : b;
            a = a.pending == 0 ? b : a;
            b = c;
            c = empty;
        }
        return a.pending == 1 ? a : b;
    }

    private static void merge(Input a, long n, Input b, long m, Output out)
            throws IOException {
        if (n == 0) {
            copy(b, m, out);
            return;
        }
        if (m == 0) {
            copy(a, n, out);
            return;
        }
        long x = a.take();
        long y = b.take();
        while (true) {
            if (x <= y) {
                out.put(x);
                if (--n == 0) {
                    out.put(y);
                    copy(b, m - 1, out);
                    return;
                }
                x = a.take();
            } else {
                out.put(y);
                if (--m == 0) {
                    out.put(x);
                    copy(a, n - 1, out);
                    return;
                }
                y = b.take();
            }
        }
    }

    private static void copy(Input in, long count, Output out)
            throws IOException {
        for (long i = 0; i < count; i++) out.put(in.take());
    }

    private static void export(Tape tape, Path stage, ByteBuffer[] buffers,
                               Stats stats) throws IOException {
        try (FileChannel source = tape.openForRead();
             FileChannel target = FileChannel.open(stage, WRITE)) {
            Input input = new Input(source, buffers[0], stats);
            Output output = new Output(target, buffers[2], stats);
            if (tape.nextLength(input) != stats.records) {
                throw new IOException("Wrong final run length");
            }
            copy(input, stats.records, output);
            output.flush();
            target.force(false);
        }
    }

    private static final class Tape {
        final Path path;
        long pending;
        long dummy;
        long offset;

        Tape(Path path) { this.path = path; }

        FileChannel openForRead() throws IOException {
            FileChannel channel = FileChannel.open(path, READ);
            try {
                return channel.position(offset);
            } catch (IOException failure) {
                try {
                    channel.close();
                } catch (IOException close) {
                    failure.addSuppressed(close);
                }
                throw failure;
            }
        }

        FileChannel openForWrite() throws IOException {
            return FileChannel.open(path, CREATE, TRUNCATE_EXISTING, WRITE);
        }

        long nextLength(Input input) throws IOException {
            if (dummy > 0) {
                dummy--;
                return 0;
            }
            long count = input.take();
            if (count < 1) throw new IOException("Invalid run length");
            return count;
        }
    }

    static final class Input {
        private final FileChannel channel;
        private final ByteBuffer buffer;
        private final Stats stats;

        Input(FileChannel channel, ByteBuffer buffer, Stats stats) {
            this.channel = channel;
            this.buffer = buffer.clear().limit(0);
            this.stats = stats;
        }

        long take() throws IOException {
            if (buffer.remaining() < WORD) {
                buffer.compact();
                while (buffer.position() < WORD) {
                    int read = channel.read(buffer);
                    if (read < 0) throw new EOFException("Incomplete record");
                    stats.read += read;
                }
                buffer.flip();
            }
            return buffer.getLong();
        }

        long offset() throws IOException {
            return channel.position() - buffer.remaining();
        }
    }

    static final class Output {
        private final FileChannel channel;
        private final ByteBuffer buffer;
        private final Stats stats;

        Output(FileChannel channel, ByteBuffer buffer, Stats stats) {
            this.channel = channel;
            this.buffer = buffer.clear();
            this.stats = stats;
        }

        void put(long value) throws IOException {
            if (buffer.remaining() < WORD) flush();
            buffer.putLong(value);
        }

        void flush() throws IOException {
            buffer.flip();
            while (buffer.hasRemaining()) stats.written += channel.write(buffer);
            buffer.clear();
        }
    }

    static final class Stats {
        long records, runs, dummy, read, written;
        int phases;
    }

    private record Scratch(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (Files.isDirectory(path)) {
                try (var entries = Files.newDirectoryStream(path)) {
                    for (Path entry : entries) Files.deleteIfExists(entry);
                }
            }
            Files.deleteIfExists(path);
        }
    }
}
