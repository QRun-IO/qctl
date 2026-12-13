/*
 * All Rights Reserved
 *
 * Copyright (c) 2025. QRunIO.   Contact: contact@qrun.io
 *
 * THE CONTENTS OF THIS PROJECT ARE PROPRIETARY AND CONFIDENTIAL.
 * UNAUTHORIZED COPYING, TRANSFERRING, OR REPRODUCTION OF ANY PART OF THIS PROJECT, VIA ANY MEDIUM, IS STRICTLY PROHIBITED.
 *
 * The receipt or possession of the source code and/or any parts thereof does not convey or imply any right to use them
 * for any purpose other than the purpose for which they were provided to you.
 */

package io.qrun.qctl.core.auth;


import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/**
 * Tests for {@link SecureFiles} (A-11 atomic owner-only restricted-file creation).
 */
class SecureFilesTest
{
   @TempDir
   Path tmp;



   @Test
   void writes_atomically_with_owner_only_file_and_private_directory() throws Exception
   {
      Path dir = tmp.resolve("credentials");
      Path target = SecureFiles.writeOwnerOnlyAtomically(dir, "api-key.abc.secret", "s3cret".getBytes(StandardCharsets.UTF_8));

      assertThat(target).isEqualTo(dir.resolve("api-key.abc.secret"));
      assertThat(Files.readString(target)).isEqualTo("s3cret");
      assertOwnerOnly(dir, true);
      assertOwnerOnly(target, false);
      assertNoTempFilesLeft(dir);
   }



   @Test
   void overwrite_replaces_content_and_keeps_owner_only_permissions() throws Exception
   {
      Path dir = tmp.resolve("credentials");
      SecureFiles.writeOwnerOnlyAtomically(dir, "a.secret", "one".getBytes(StandardCharsets.UTF_8));
      Path target = SecureFiles.writeOwnerOnlyAtomically(dir, "a.secret", "two".getBytes(StandardCharsets.UTF_8));
      assertThat(Files.readString(target)).isEqualTo("two");
      assertOwnerOnly(target, false);
      assertNoTempFilesLeft(dir);
   }



   @Test
   void tightens_an_existing_world_readable_directory_on_posix() throws Exception
   {
      assumeTrue(SecureFiles.isPosix(tmp), "POSIX-only");
      Path dir = Files.createDirectory(tmp.resolve("loose"));
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
      SecureFiles.ensurePrivateDirectory(dir);
      assertThat(Files.getPosixFilePermissions(dir)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
   }



   @Test
   void temp_file_is_deleted_when_the_atomic_move_fails() throws Exception
   {
      Path dir = tmp.resolve("credentials");
      SecureFiles.ensurePrivateDirectory(dir);
      // A non-empty directory at the target path makes the replacing move fail after the temp file is written.
      Path blocker = Files.createDirectories(dir.resolve("blocked.secret"));
      Files.writeString(blocker.resolve("child"), "x");

      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(dir, "blocked.secret", "data".getBytes(StandardCharsets.UTF_8)))
         .isInstanceOf(IOException.class);
      assertNoTempFilesLeft(dir);
   }



   @Test
   void rejects_unsafe_file_names_before_touching_disk()
   {
      Path dir = tmp.resolve("credentials");
      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(dir, "../escape", new byte[] {1}))
         .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(dir, "a\nb", new byte[] {1}))
         .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(dir, "..", new byte[] {1}))
         .isInstanceOf(IllegalArgumentException.class);
      assertThat(Files.exists(dir)).isFalse();
   }



   @Test
   void rejects_symlinked_target_and_symlinked_directory() throws Exception
   {
      Path dir = tmp.resolve("credentials");
      SecureFiles.ensurePrivateDirectory(dir);
      Path elsewhere = Files.writeString(tmp.resolve("victim.txt"), "original");
      Path link = dir.resolve("linked.secret");
      assumeTrue(tryCreateSymlink(link, elsewhere), "symbolic links not permitted on this host");

      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(dir, "linked.secret", "x".getBytes(StandardCharsets.UTF_8)))
         .isInstanceOf(IOException.class)
         .hasMessageContaining("symbolic link");
      assertThat(Files.readString(elsewhere)).isEqualTo("original");

      Path realDir = Files.createDirectory(tmp.resolve("real-dir"));
      Path linkDir = tmp.resolve("link-dir");
      assumeTrue(tryCreateSymlink(linkDir, realDir), "symbolic links not permitted on this host");
      assertThatThrownBy(() -> SecureFiles.writeOwnerOnlyAtomically(linkDir, "a.secret", "x".getBytes(StandardCharsets.UTF_8)))
         .isInstanceOf(IOException.class)
         .hasMessageContaining("symbolic link");
   }



   @Test
   void delete_verified_reports_presence_and_does_not_follow_links() throws Exception
   {
      Path dir = tmp.resolve("credentials");
      Path file = SecureFiles.writeOwnerOnlyAtomically(dir, "a.secret", "x".getBytes(StandardCharsets.UTF_8));
      assertThat(SecureFiles.deleteVerified(file)).isTrue();
      assertThat(Files.exists(file)).isFalse();
      assertThat(SecureFiles.deleteVerified(file)).isFalse();

      Path victim = Files.writeString(tmp.resolve("victim.txt"), "keep");
      Path link = dir.resolve("link.secret");
      if(tryCreateSymlink(link, victim))
      {
         assertThat(SecureFiles.deleteVerified(link)).isTrue();
         assertThat(Files.readString(victim)).isEqualTo("keep");
      }
   }



   @Test
   void restrict_to_owner_applies_owner_only_permissions() throws Exception
   {
      Path file = Files.writeString(tmp.resolve("plain.txt"), "x");
      SecureFiles.restrictToOwner(file);
      assertOwnerOnly(file, false);
   }



   /**
    * Asserts POSIX 0600/0700 or an owner-only ACL.
    */
   private static void assertOwnerOnly(Path path, boolean directory) throws IOException
   {
      if(SecureFiles.isPosix(path))
      {
         Set<PosixFilePermission> expected = directory
            ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
            : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
         assertThat(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)).isEqualTo(expected);
         return;
      }
      AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      assertThat(view).isNotNull();
      UserPrincipal owner = view.getOwner();
      assertThat(view.getAcl()).isNotEmpty();
      for(AclEntry entry : view.getAcl())
      {
         if(entry.type() == AclEntryType.ALLOW)
         {
            assertThat(entry.principal()).isEqualTo(owner);
         }
      }
   }



   /**
    * Asserts that no credential temp files remain in the directory.
    */
   private static void assertNoTempFilesLeft(Path dir) throws IOException
   {
      try(Stream<Path> files = Files.list(dir))
      {
         assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.startsWith(".qctl-cred-"));
      }
   }



   /**
    * Creates a symlink, returning false when the host does not permit it (e.g. unprivileged Windows).
    */
   private static boolean tryCreateSymlink(Path link, Path target)
   {
      try
      {
         Files.createSymbolicLink(link, target);
         return true;
      }
      catch(IOException | UnsupportedOperationException | SecurityException e)
      {
         return false;
      }
   }
}
