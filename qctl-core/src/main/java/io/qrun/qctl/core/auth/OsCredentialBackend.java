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
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;


/**
 * OS-native protected credential storage backend:
 * Windows DPAPI (CurrentUser scope, stored encrypted with strict user ACL),
 * macOS Keychain via {@code /usr/bin/security}, and Linux Secret Service via {@code secret-tool}.
 *
 * @since 0.2.0
 */
public final class OsCredentialBackend implements SecretBackend
{
   private static final String SERVICE_NAME        = "io.qrun.qctl";
   private static final String DPAPI_FILE_NAME     = "credentials.dpapi";
   private static final String RESTRICTED_FILE     = "credentials.secret";
   private static final long   PROCESS_TIMEOUT_SEC = 10L;

   private final Path     configDir;
   private final Platform platform;
   private final boolean  allowRestrictedFileFallback;



   /**
    * Creates an OS credential backend rooted at the given configuration directory.
    *
    * @param configDir configuration directory used for DPAPI blobs or explicit headless fallback
    */
   public OsCredentialBackend(Path configDir)
   {
      this(configDir, detectPlatform(), "file".equalsIgnoreCase(System.getenv("QCTL_CREDENTIAL_STORE")));
   }



   /**
    * Package-private constructor for deterministic testing.
    *
    * @param configDir                   configuration directory
    * @param platform                    target OS platform
    * @param allowRestrictedFileFallback whether owner-only file fallback is permitted on headless Linux
    */
   OsCredentialBackend(Path configDir, Platform platform, boolean allowRestrictedFileFallback)
   {
      this.configDir = configDir;
      this.platform = platform;
      this.allowRestrictedFileFallback = allowRestrictedFileFallback;
   }



   @Override
   public Optional<String> read(String account) throws IOException
   {
      if(platform == Platform.WINDOWS)
      {
         return readWindowsDpapi();
      }
      if(platform == Platform.MACOS)
      {
         return readMacOsKeychain(account);
      }
      return readLinuxSecretService(account);
   }



   @Override
   public void write(String account, String secret) throws IOException
   {
      if(platform == Platform.WINDOWS)
      {
         writeWindowsDpapi(secret);
         return;
      }
      if(platform == Platform.MACOS)
      {
         writeMacOsKeychain(account, secret);
         return;
      }
      writeLinuxSecretService(account, secret);
   }



   @Override
   public void delete(String account) throws IOException
   {
      if(platform == Platform.WINDOWS)
      {
         Files.deleteIfExists(configDir.resolve(DPAPI_FILE_NAME));
         return;
      }
      if(platform == Platform.MACOS)
      {
         deleteMacOsKeychain(account);
         return;
      }
      deleteLinuxSecretService(account);
   }



   @Override
   public String backendName()
   {
      if(platform == Platform.WINDOWS)
      {
         return "windows-dpapi";
      }
      if(platform == Platform.MACOS)
      {
         return "macos-keychain";
      }
      return allowRestrictedFileFallback ? "linux-restricted-file" : "linux-secret-service";
   }



   /**
    * Reads and decrypts the stored secret from the Windows DPAPI blob.
    *
    * @return optional decrypted secret
    * @throws IOException if DPAPI decryption fails
    */
   private Optional<String> readWindowsDpapi() throws IOException
   {
      Path blobPath = configDir.resolve(DPAPI_FILE_NAME);
      if(!Files.exists(blobPath))
      {
         return Optional.empty();
      }
      String encrypted = Files.readString(blobPath, StandardCharsets.UTF_8).trim();
      if(encrypted.isEmpty())
      {
         return Optional.empty();
      }
      String script =
         "Add-Type -AssemblyName System.Security; "
            + "$b64 = [Console]::In.ReadToEnd().Trim(); "
            + "$bytes = [Convert]::FromBase64String($b64); "
            + "$plain = [System.Security.Cryptography.ProtectedData]::Unprotect("
            + "$bytes, $null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
            + "[Console]::Out.Write([System.Text.Encoding]::UTF8.GetString($plain))";
      CommandResult result = runProcess(List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script), encrypted);
      if(result.exitCode != 0)
      {
         throw new IOException("Windows DPAPI decrypt failed: " + result.stderr.trim());
      }
      String secret = result.stdout.trim();
      return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
   }



   /**
    * Encrypts and stores the secret in the Windows DPAPI blob with owner-only ACLs.
    *
    * @param secret plaintext secret to protect
    * @throws IOException if DPAPI encryption or file writing fails
    */
   private void writeWindowsDpapi(String secret) throws IOException
   {
      Files.createDirectories(configDir);
      String script =
         "Add-Type -AssemblyName System.Security; "
            + "$plain = [System.Text.Encoding]::UTF8.GetBytes([Console]::In.ReadToEnd()); "
            + "$enc = [System.Security.Cryptography.ProtectedData]::Protect("
            + "$plain, $null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
            + "[Console]::Out.Write([Convert]::ToBase64String($enc))";
      CommandResult result = runProcess(List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script), secret);
      if(result.exitCode != 0)
      {
         throw new IOException("Windows DPAPI encrypt failed: " + result.stderr.trim());
      }
      Path blobPath = configDir.resolve(DPAPI_FILE_NAME);
      Files.writeString(blobPath, result.stdout.trim(), StandardCharsets.UTF_8);
      applyRestrictivePermissions(blobPath);
   }



   /**
    * Reads a secret for the given account from macOS Keychain.
    *
    * @param account account identifier
    * @return optional secret value
    * @throws IOException if invoking {@code /usr/bin/security} fails
    */
   private Optional<String> readMacOsKeychain(String account) throws IOException
   {
      CommandResult result = runProcess(
         List.of("/usr/bin/security", "find-generic-password", "-s", SERVICE_NAME, "-a", account, "-w"),
         null
      );
      if(result.exitCode != 0)
      {
         return Optional.empty();
      }
      String secret = result.stdout.trim();
      return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
   }



   /**
    * Writes or updates a secret for the given account in macOS Keychain via interactive stdin.
    *
    * @param account account identifier
    * @param secret  plaintext secret to store
    * @throws IOException if writing to Keychain fails
    */
   private void writeMacOsKeychain(String account, String secret) throws IOException
   {
      // Use security -i interactive stdin so the secret is never exposed in argv/ps output.
      String cmd = "add-generic-password -U -s " + SERVICE_NAME + " -a " + account + " -w " + quoteForSecurity(secret) + "\n";
      CommandResult result = runProcess(List.of("/usr/bin/security", "-i"), cmd);
      if(result.exitCode != 0)
      {
         throw new IOException("macOS Keychain write failed: " + result.stderr.trim());
      }
   }



   /**
    * Removes the stored secret for the given account from macOS Keychain.
    *
    * @param account account identifier
    * @throws IOException if invoking {@code /usr/bin/security} fails
    */
   private void deleteMacOsKeychain(String account) throws IOException
   {
      runProcess(List.of("/usr/bin/security", "delete-generic-password", "-s", SERVICE_NAME, "-a", account), null);
   }



   /**
    * Reads a secret from Linux Secret Service or the explicit restricted file fallback.
    *
    * @param account account identifier
    * @return optional secret value
    * @throws IOException if Secret Service is unavailable or reading fails
    */
   private Optional<String> readLinuxSecretService(String account) throws IOException
   {
      if(allowRestrictedFileFallback)
      {
         return readRestrictedFile();
      }
      try
      {
         CommandResult result = runProcess(
            List.of("secret-tool", "lookup", "service", SERVICE_NAME, "account", account),
            null
         );
         if(result.exitCode != 0)
         {
            return Optional.empty();
         }
         String secret = result.stdout.trim();
         return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
      }
      catch(IOException e)
      {
         throw new IOException(
            "Linux Secret Service (secret-tool) is unavailable. Install libsecret-tools, use QCTL_API_KEY in CI, "
               + "or explicitly opt into restricted 0600 file storage with QCTL_CREDENTIAL_STORE=file.",
            e
         );
      }
   }



   /**
    * Writes a secret to Linux Secret Service or the explicit restricted file fallback.
    *
    * @param account account identifier
    * @param secret  plaintext secret to store
    * @throws IOException if Secret Service is unavailable or writing fails
    */
   private void writeLinuxSecretService(String account, String secret) throws IOException
   {
      if(allowRestrictedFileFallback)
      {
         writeRestrictedFile(secret);
         return;
      }
      try
      {
         CommandResult result = runProcess(
            List.of("secret-tool", "store", "--label=qctl API key", "service", SERVICE_NAME, "account", account),
            secret
         );
         if(result.exitCode != 0)
         {
            throw new IOException("Linux Secret Service write failed: " + result.stderr.trim());
         }
      }
      catch(IOException e)
      {
         throw new IOException(
            "Linux Secret Service (secret-tool) is unavailable. Install libsecret-tools, use QCTL_API_KEY in CI, "
               + "or explicitly opt into restricted 0600 file storage with QCTL_CREDENTIAL_STORE=file.",
            e
         );
      }
   }



   /**
    * Removes the stored secret from Linux Secret Service and any restricted fallback file.
    *
    * @param account account identifier
    * @throws IOException if deleting the fallback file fails
    */
   private void deleteLinuxSecretService(String account) throws IOException
   {
      Files.deleteIfExists(configDir.resolve(RESTRICTED_FILE));
      if(!allowRestrictedFileFallback)
      {
         try
         {
            runProcess(List.of("secret-tool", "clear", "service", SERVICE_NAME, "account", account), null);
         }
         catch(IOException ignored)
         {
            // secret-tool may not be installed on headless hosts when clearing credentials
         }
      }
   }



   /**
    * Reads the secret from the owner-only restricted fallback file.
    *
    * @return optional secret value
    * @throws IOException if reading the file fails
    */
   private Optional<String> readRestrictedFile() throws IOException
   {
      Path file = configDir.resolve(RESTRICTED_FILE);
      if(!Files.exists(file))
      {
         return Optional.empty();
      }
      String value = Files.readString(file, StandardCharsets.UTF_8).trim();
      return value.isEmpty() ? Optional.empty() : Optional.of(value);
   }



   /**
    * Writes the secret to the owner-only restricted fallback file and tightens permissions.
    *
    * @param secret plaintext secret to store
    * @throws IOException if writing the file or setting permissions fails
    */
   private void writeRestrictedFile(String secret) throws IOException
   {
      Files.createDirectories(configDir);
      Path file = configDir.resolve(RESTRICTED_FILE);
      Files.writeString(file, secret, StandardCharsets.UTF_8);
      applyRestrictivePermissions(file);
   }



   /**
    * Restricts file permissions to the current owner (POSIX 0600 or Windows NTFS owner-only ACL).
    *
    * @param path file path to restrict
    * @throws IOException if updating file permissions fails
    */
   static void applyRestrictivePermissions(Path path) throws IOException
   {
      try
      {
         Set<PosixFilePermission> ownerOnly = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
         Files.setPosixFilePermissions(path, ownerOnly);
         return;
      }
      catch(UnsupportedOperationException ignored)
      {
         // Non-POSIX filesystem (e.g. Windows NTFS); apply explicit owner-only ACL below.
      }
      AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class);
      if(aclView != null)
      {
         UserPrincipal owner = aclView.getOwner();
         AclEntry entry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(EnumSet.allOf(AclEntryPermission.class))
            .build();
         aclView.setAcl(List.of(entry));
      }
   }



   /**
    * Escapes and quotes a value for {@code /usr/bin/security -i} command input.
    *
    * @param value raw string value
    * @return quoted string safe for interactive security command syntax
    */
   private static String quoteForSecurity(String value)
   {
      return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
   }



   /**
    * Executes an external OS credential helper with optional UTF-8 stdin and bounded timeout.
    *
    * @param command executable and arguments
    * @param stdin   optional input written to the process standard input
    * @return process exit code, stdout, and stderr
    * @throws IOException if starting the process fails, times out, or is interrupted
    */
   private static CommandResult runProcess(List<String> command, String stdin) throws IOException
   {
      ProcessBuilder pb = new ProcessBuilder(command);
      Process process = pb.start();
      if(stdin != null)
      {
         try(OutputStream os = process.getOutputStream())
         {
            os.write(stdin.getBytes(StandardCharsets.UTF_8));
         }
      }
      else
      {
         process.getOutputStream().close();
      }
      try
      {
         boolean finished = process.waitFor(PROCESS_TIMEOUT_SEC, TimeUnit.SECONDS);
         if(!finished)
         {
            process.destroyForcibly();
            throw new IOException("Credential store command timed out: " + command.get(0));
         }
         String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
         String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
         return new CommandResult(process.exitValue(), stdout, stderr);
      }
      catch(InterruptedException ie)
      {
         Thread.currentThread().interrupt();
         throw new IOException("Interrupted waiting for credential store command", ie);
      }
   }



   /**
    * Detects the current host operating system platform from {@code os.name}.
    *
    * @return detected platform
    */
   static Platform detectPlatform()
   {
      String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
      if(os.contains("win"))
      {
         return Platform.WINDOWS;
      }
      if(os.contains("mac"))
      {
         return Platform.MACOS;
      }
      return Platform.LINUX;
   }



   enum Platform
   {
      WINDOWS,
      MACOS,
      LINUX
   }



   private record CommandResult(int exitCode, String stdout, String stderr)
   {
   }
}
