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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;


/**
 * Owner-only, symlink-safe, atomic file persistence for credential material.
 *
 * <p>Guarantees provided by {@link #writeOwnerOnlyAtomically(Path, String, byte[])}:</p>
 * <ul>
 *    <li>The parent directory is private (POSIX {@code 0700} or an owner-only Windows ACL)
 *        and is not a symbolic link.</li>
 *    <li>The target is not a symbolic link.</li>
 *    <li>Bytes are only written to a temporary file in the same directory after owner-only
 *        permissions are in place (atomically at creation on POSIX; applied and verified on an empty
 *        file on Windows).</li>
 *    <li>The temporary file atomically replaces the target ({@code ATOMIC_MOVE} with
 *        {@code REPLACE_EXISTING}, falling back to {@code REPLACE_EXISTING} only when atomic moves are
 *        unsupported) and is deleted on any failure.</li>
 * </ul>
 *
 * @since 0.2.1
 */
public final class SecureFiles
{
   private static final Set<PosixFilePermission> OWNER_RW  =
      EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
   private static final Set<PosixFilePermission> OWNER_RWX =
      EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
   private static final String TEMP_PREFIX = ".qctl-cred-";
   private static final String TEMP_SUFFIX = ".tmp";



   /**
    * Non-instantiable utility class.
    */
   private SecureFiles()
   {
   }



   /**
    * Atomically writes owner-only credential bytes to {@code dir/fileName}.
    *
    * @param dir      private parent directory (created if missing)
    * @param fileName target file name (no path separators)
    * @param data     bytes to persist
    * @return the target path
    * @throws IOException if any security precondition fails or the write cannot be completed
    */
   public static Path writeOwnerOnlyAtomically(Path dir, String fileName, byte[] data) throws IOException
   {
      CredentialValidation.requireSafeIdentifier(fileName, "Credential file name");
      if(fileName.chars().allMatch(c -> c == '.'))
      {
         throw new IllegalArgumentException("Credential file name must not be a directory reference");
      }
      ensurePrivateDirectory(dir);
      Path target = dir.resolve(fileName);
      rejectSymlink(target, "Credential file");
      Path tmp = createOwnerOnlyTempFile(dir);
      boolean moved = false;
      try
      {
         try(FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
         {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while(buffer.hasRemaining())
            {
               channel.write(buffer);
            }
            channel.force(true);
         }
         rejectSymlink(target, "Credential file");
         try
         {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
         }
         catch(AtomicMoveNotSupportedException e)
         {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
         }
         moved = true;
         return target;
      }
      finally
      {
         if(!moved)
         {
            Files.deleteIfExists(tmp);
         }
      }
   }



   /**
    * Ensures the directory exists, is not a symbolic link, and is private to the current user.
    *
    * @param dir directory to create or tighten
    * @throws IOException if the directory is a symlink or cannot be made private
    */
   public static void ensurePrivateDirectory(Path dir) throws IOException
   {
      rejectSymlink(dir, "Credential directory");
      if(isPosix(dir))
      {
         if(!Files.exists(dir, LinkOption.NOFOLLOW_LINKS))
         {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_RWX));
         }
         rejectSymlink(dir, "Credential directory");
         Files.setPosixFilePermissions(dir, OWNER_RWX);
         Set<PosixFilePermission> actual = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS);
         if(!actual.equals(OWNER_RWX))
         {
            throw new IOException("Credential directory is not private (0700): " + dir);
         }
         return;
      }
      if(!Files.exists(dir, LinkOption.NOFOLLOW_LINKS))
      {
         Files.createDirectories(dir);
      }
      rejectSymlink(dir, "Credential directory");
      restrictAclToOwner(dir, true);
      verifyOwnerOnlyAcl(dir);
   }



   /**
    * Restricts an existing file or directory to its owner (POSIX {@code 0600}/{@code 0700} or owner-only ACL).
    *
    * @param path path to restrict
    * @throws IOException if permissions cannot be applied or verified
    */
   public static void restrictToOwner(Path path) throws IOException
   {
      rejectSymlink(path, "Credential path");
      boolean directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
      if(isPosix(path))
      {
         Files.setPosixFilePermissions(path, directory ? OWNER_RWX : OWNER_RW);
         return;
      }
      restrictAclToOwner(path, directory);
      verifyOwnerOnlyAcl(path);
   }



   /**
    * Deletes a credential file if present, refusing to follow symbolic links.
    *
    * @param file file to delete
    * @return {@code true} if a file was deleted, {@code false} if none existed
    * @throws IOException if deletion fails or the file still exists afterwards
    */
   public static boolean deleteVerified(Path file) throws IOException
   {
      if(!Files.exists(file, LinkOption.NOFOLLOW_LINKS))
      {
         return false;
      }
      Files.delete(file);
      if(Files.exists(file, LinkOption.NOFOLLOW_LINKS))
      {
         throw new IOException("File still present after deletion: " + file.getFileName());
      }
      return true;
   }



   /**
    * Returns whether the file store of the given path (or its nearest existing ancestor) supports POSIX permissions.
    *
    * @param path path to inspect
    * @return {@code true} when POSIX permissions are supported
    */
   static boolean isPosix(Path path)
   {
      return path.getFileSystem().supportedFileAttributeViews().contains("posix");
   }



   /**
    * Creates an empty temporary file in {@code dir} that is owner-only before any data is written.
    *
    * @param dir private directory
    * @return temporary file path
    * @throws IOException if the file cannot be created or restricted
    */
   private static Path createOwnerOnlyTempFile(Path dir) throws IOException
   {
      if(isPosix(dir))
      {
         // Owner-only permissions are applied atomically at creation time.
         Path tmp = Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX, PosixFilePermissions.asFileAttribute(OWNER_RW));
         Set<PosixFilePermission> actual = Files.getPosixFilePermissions(tmp, LinkOption.NOFOLLOW_LINKS);
         if(!actual.equals(OWNER_RW))
         {
            Files.deleteIfExists(tmp);
            throw new IOException("Temporary credential file is not owner-only (0600)");
         }
         return tmp;
      }
      Path tmp = Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX);
      try
      {
         restrictAclToOwner(tmp, false);
         verifyOwnerOnlyAcl(tmp);
         if(Files.size(tmp) != 0L)
         {
            throw new IOException("Temporary credential file is unexpectedly non-empty");
         }
         return tmp;
      }
      catch(IOException | RuntimeException e)
      {
         Files.deleteIfExists(tmp);
         throw e;
      }
   }



   /**
    * Replaces the ACL of a path with a single owner-only ALLOW entry.
    *
    * @param path      path to restrict
    * @param directory whether the path is a directory (adds inheritance flags)
    * @throws IOException if no ACL view is available or the ACL cannot be written
    */
   private static void restrictAclToOwner(Path path, boolean directory) throws IOException
   {
      AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      if(view == null)
      {
         throw new IOException("Owner-only permissions are not supported on this file system: " + path);
      }
      UserPrincipal owner = view.getOwner();
      AclEntry.Builder builder = AclEntry.newBuilder()
         .setType(AclEntryType.ALLOW)
         .setPrincipal(owner)
         .setPermissions(EnumSet.allOf(AclEntryPermission.class));
      if(directory)
      {
         builder.setFlags(EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT));
      }
      view.setAcl(List.of(builder.build()));
   }



   /**
    * Verifies that every ACL entry of a path grants access only to its owner.
    *
    * @param path path to verify
    * @throws IOException if the ACL grants access to any other principal
    */
   private static void verifyOwnerOnlyAcl(Path path) throws IOException
   {
      AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      if(view == null)
      {
         throw new IOException("Owner-only permissions cannot be verified on this file system: " + path);
      }
      UserPrincipal owner = view.getOwner();
      for(AclEntry entry : view.getAcl())
      {
         if(entry.type() == AclEntryType.ALLOW && !owner.equals(entry.principal()))
         {
            throw new IOException("Credential path grants access to a non-owner principal: " + path.getFileName());
         }
      }
   }



   /**
    * Rejects symbolic links (checked without following links).
    *
    * @param path  path to inspect
    * @param label human-readable label for the error message
    * @throws IOException if the path is a symbolic link
    */
   private static void rejectSymlink(Path path, String label) throws IOException
   {
      if(Files.isSymbolicLink(path))
      {
         throw new IOException(label + " must not be a symbolic link: " + path);
      }
   }
}
