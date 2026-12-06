package io.github.worldautofish.cloud;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Set;

/**
 * Writes a file so that a crash never leaves half of it: the content goes into a temporary file
 * next to it, which then takes the place of the real one. These calls touch the disk; keep them
 * off the game thread.
 */
final class AtomicFiles {
   private static final Set<PosixFilePermission> OWNER_ONLY = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

   private AtomicFiles() {
   }

   /**
    * Replaces the file's content. With {@code ownerOnly} the file is readable and writable by its
    * owner alone where the file system knows such permissions (elsewhere it keeps the folder's).
    * Callers must not write the same file from two threads at once.
    */
   static void write(Path file, byte[] content, boolean ownerOnly) throws IOException {
      Path target = file.toAbsolutePath();
      Path dir = target.getParent();
      Files.createDirectories(dir);
      Path temp = dir.resolve(target.getFileName() + ".tmp");
      boolean posix = ownerOnly && target.getFileSystem().supportedFileAttributeViews().contains("posix");
      Files.deleteIfExists(temp);
      if (posix) {
         Files.createFile(temp, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
      }
      try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
         ByteBuffer buffer = ByteBuffer.wrap(content);
         while (buffer.hasRemaining()) {
            channel.write(buffer);
         }
         channel.force(true);
      }
      try {
         Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
         Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
      if (posix) {
         try {
            Files.setPosixFilePermissions(target, OWNER_ONLY);
         } catch (IOException | UnsupportedOperationException e) {
            // The file was created owner-only already; nothing more to do.
         }
      }
   }

   /**
    * Moves a file that could not be read out of the way, as {@code <name>.damaged-<stamp>}, so a
    * person can still look at it. Returns the new path, or null when it could not be moved.
    */
   static Path setAside(Path file, long stamp) {
      try {
         Path target = file.toAbsolutePath();
         Path aside = target.resolveSibling(target.getFileName() + ".damaged-" + stamp);
         Files.move(target, aside, StandardCopyOption.REPLACE_EXISTING);
         return aside;
      } catch (IOException | RuntimeException e) {
         return null;
      }
   }
}
