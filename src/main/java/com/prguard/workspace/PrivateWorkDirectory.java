package com.prguard.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

public final class PrivateWorkDirectory {
    private PrivateWorkDirectory() {}

    public static Path create(String prefix) throws IOException {
        Path home = Path.of(System.getProperty("user.home"));
        if (Files.getFileStore(home).supportsFileAttributeView("posix")) {
            return Files.createTempDirectory(home, prefix,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        return Files.createTempDirectory(home, prefix);
    }
}
