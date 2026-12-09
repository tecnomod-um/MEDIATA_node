package org.taniwha.util;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;

public final class DurableFiles {
    private DurableFiles() { }

    /** Persist rename/create/delete metadata as well as file contents on the deployed POSIX filesystem. */
    public static void forceDirectory(Path directory) throws IOException {
        if (!Files.getFileStore(directory).supportsFileAttributeView("posix")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
}
