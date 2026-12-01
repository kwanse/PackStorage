package packstorage;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import static java.nio.file.StandardOpenOption.WRITE;

public final class FileLockProbe {
    public static void main(String[] args) throws Exception {
        try (var channel = FileChannel.open(Path.of(args[0]), WRITE)) {
            System.exit(channel.tryLock() == null ? 1 : 0);
        }
    }
}
