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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;


/**
 * OS-native protected credential storage backend:
 * Windows DPAPI (CurrentUser scope, ciphertext stored in an owner-only file),
 * macOS Keychain via {@code /usr/bin/security}, and Linux Secret Service via {@code secret-tool}
 * (with an explicit owner-only restricted-file fallback for headless Linux).
 *
 * <p>Every account identifier is validated as a safe identifier and every secret is rejected if it
 * contains control characters before any store is touched or any helper command is constructed.
 * Files are written atomically with owner-only permissions via {@link SecureFiles}.</p>
 *
 * @since 0.2.0
 */
public final class OsCredentialBackend implements SecretBackend
{
   /** Keychain / Secret Service service name under which all qctl credentials are stored. */
   static final String SERVICE_NAME = CredentialValidation.requireSafeIdentifier("io.qrun.qctl", "Service name");

   /** Name of the private sub-directory of the config directory that holds credential files. */
   static final String SECRETS_DIR_NAME = "credentials";

   /** Exit code of /usr/bin/security when the requested keychain item does not exist. */
   static final int MACOS_ITEM_NOT_FOUND = 44;

   static final String STORE_DPAPI           = "windows-dpapi";
   static final String STORE_KEYCHAIN        = "macos-keychain";
   static final String STORE_SECRET_SERVICE  = "linux-secret-service";
   static final String STORE_RESTRICTED_FILE = "linux-restricted-file";

   private static final String  SECURITY_BIN           = "/usr/bin/security";
   private static final String  SECRET_TOOL_BIN        = "secret-tool";
   private static final String  DPAPI_SUFFIX           = ".dpapi";
   private static final String  SECRET_SUFFIX          = ".secret";
   private static final String  LEGACY_DPAPI_FILE      = "credentials.dpapi";
   private static final String  LEGACY_RESTRICTED_FILE = "credentials.secret";
   private static final long    PROCESS_TIMEOUT_SEC    = 10L;
   private static final Pattern BASE64                 = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
   private static final String  SECRET_TOOL_GUIDANCE   =
      "Linux Secret Service (secret-tool) is unavailable. Install libsecret-tools, use QCTL_API_KEY in CI, "
         + "or explicitly opt into restricted owner-only file storage with QCTL_CREDENTIAL_STORE=file.";

   private final Path          configDir;
   private final Path          secretsDir;
   private final Platform      platform;
   private final boolean       allowRestrictedFileFallback;
   private final CommandRunner runner;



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
    * Package-private constructor for deterministic platform selection.
    *
    * @param configDir                   configuration directory
    * @param platform                    target OS platform
    * @param allowRestrictedFileFallback whether owner-only file fallback is permitted on headless Linux
    */
   OsCredentialBackend(Path configDir, Platform platform, boolean allowRestrictedFileFallback)
   {
      this(configDir, platform, allowRestrictedFileFallback, OsCredentialBackend::runProcess);
   }



   /**
    * Package-private constructor for deterministic testing with a fake credential helper runner.
    *
    * @param configDir                   configuration directory
    * @param platform                    target OS platform
    * @param allowRestrictedFileFallback whether owner-only file fallback is permitted on headless Linux
    * @param runner                      executes OS credential helper commands
    */
   OsCredentialBackend(Path configDir, Platform platform, boolean allowRestrictedFileFallback, CommandRunner runner)
   {
      this.configDir = configDir;
      this.secretsDir = configDir.resolve(SECRETS_DIR_NAME);
      this.platform = platform;
      this.allowRestrictedFileFallback = allowRestrictedFileFallback;
      this.runner = runner;
   }



   @Override
   public Optional<String> read(String account) throws IOException
   {
      String acct = CredentialValidation.requireSafeIdentifier(account, "Credential account");
      if(platform == Platform.WINDOWS)
      {
         return readWindowsDpapi(acct);
      }
      if(platform == Platform.MACOS)
      {
         return readMacOsKeychain(acct);
      }
      if(allowRestrictedFileFallback)
      {
         return readRestrictedFile(acct);
      }
      return readLinuxSecretService(acct);
   }



   @Override
   public void write(String account, String secret) throws IOException
   {
      String acct = CredentialValidation.requireSafeIdentifier(account, "Credential account");
      String value = CredentialValidation.requireValidSecret(secret, "Credential value");
      if(platform == Platform.WINDOWS)
      {
         writeWindowsDpapi(acct, value);
         return;
      }
      if(platform == Platform.MACOS)
      {
         writeMacOsKeychain(acct, value);
         return;
      }
      if(allowRestrictedFileFallback)
      {
         SecureFiles.writeOwnerOnlyAtomically(secretsDir, acct + SECRET_SUFFIX, value.getBytes(StandardCharsets.UTF_8));
         return;
      }
      writeLinuxSecretService(acct, value);
   }



   @Override
   public List<DeletionOutcome> delete(String account)
   {
      String acct;
      try
      {
         acct = CredentialValidation.requireSafeIdentifier(account, "Credential account");
      }
      catch(IllegalArgumentException e)
      {
         return List.of(DeletionOutcome.failed(backendName(), e.getMessage()));
      }
      if(platform == Platform.WINDOWS)
      {
         return List.of(deleteFiles(STORE_DPAPI, candidateFiles(acct, DPAPI_SUFFIX, LEGACY_DPAPI_FILE)));
      }
      if(platform == Platform.MACOS)
      {
         return List.of(deleteMacOsKeychain(acct));
      }
      // Linux: clean the restricted file and Secret Service independently; one failing never skips the other.
      List<DeletionOutcome> outcomes = new ArrayList<>();
      outcomes.add(deleteFiles(STORE_RESTRICTED_FILE, candidateFiles(acct, SECRET_SUFFIX, LEGACY_RESTRICTED_FILE)));
      outcomes.add(deleteLinuxSecretService(acct));
      return List.copyOf(outcomes);
   }



   @Override
   public String backendName()
   {
      if(platform == Platform.WINDOWS)
      {
         return STORE_DPAPI;
      }
      if(platform == Platform.MACOS)
      {
         return STORE_KEYCHAIN;
      }
      return allowRestrictedFileFallback ? STORE_RESTRICTED_FILE : STORE_SECRET_SERVICE;
   }



   /**
    * Builds the {@code /usr/bin/security -i} command line that stores a keychain item.
    *
    * <p>Why: {@code security -i} is a line-oriented interpreter, so the secret is passed on stdin
    * (never in argv / {@code ps} output). Control characters are rejected and the account is
    * constrained to a safe character set so the value can never terminate the command or start a
    * second one. The result is verified to contain exactly one trailing newline.</p>
    *
    * @param account safe account identifier
    * @param secret  secret value without control characters
    * @return single interactive command terminated by one newline
    * @throws IllegalArgumentException if any value is unsafe
    */
   static String buildSecurityAddCommand(String account, String secret)
   {
      String acct = CredentialValidation.requireSafeIdentifier(account, "Credential account");
      String service = CredentialValidation.requireSafeIdentifier(SERVICE_NAME, "Service name");
      String value = CredentialValidation.requireValidSecret(secret, "Credential value");
      String command = "add-generic-password -U -s " + service + " -a " + acct + " -w " + quoteForSecurity(value) + "\n";
      if(command.indexOf('\n') != command.length() - 1 || command.indexOf('\r') >= 0)
      {
         throw new IllegalArgumentException("Keychain command must be a single line");
      }
      return command;
   }



   /**
    * Maps a {@code security delete-generic-password} exit code to a deletion status.
    *
    * @param exitCode process exit code
    * @return {@code DELETED} for 0, {@code ABSENT} for 44 (item not found), otherwise {@code FAILED}
    */
   static DeletionOutcome.Status classifyMacOsDeleteExit(int exitCode)
   {
      if(exitCode == 0)
      {
         return DeletionOutcome.Status.DELETED;
      }
      if(exitCode == MACOS_ITEM_NOT_FOUND)
      {
         return DeletionOutcome.Status.ABSENT;
      }
      return DeletionOutcome.Status.FAILED;
   }



   /**
    * Returns the credential file locations for an account: the private secrets directory and, for
    * the legacy account only, the pre-0.2.1 location directly in the config directory.
    *
    * @param account    safe account identifier
    * @param suffix     file suffix ({@code .dpapi} or {@code .secret})
    * @param legacyName legacy file name used before per-account files
    * @return ordered candidate paths (primary first)
    */
   private List<Path> candidateFiles(String account, String suffix, String legacyName)
   {
      Path primary = secretsDir.resolve(account + suffix);
      if(LEGACY_ACCOUNT.equals(account))
      {
         return List.of(primary, configDir.resolve(legacyName));
      }
      return List.of(primary);
   }



   /**
    * Reads the first non-empty candidate file, refusing to follow symbolic links.
    *
    * @param candidates ordered candidate paths
    * @return optional trimmed file content
    * @throws IOException if a candidate is a symbolic link or cannot be read
    */
   private static Optional<String> readFirstFile(List<Path> candidates) throws IOException
   {
      for(Path file : candidates)
      {
         if(Files.isSymbolicLink(file))
         {
            throw new IOException("Credential file must not be a symbolic link: " + file);
         }
         if(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
         {
            String value = Files.readString(file, StandardCharsets.UTF_8).trim();
            if(!value.isEmpty())
            {
               return Optional.of(value);
            }
         }
      }
      return Optional.empty();
   }



   /**
    * Deletes every candidate file of one store and verifies removal.
    *
    * @param store      store name used in the outcome
    * @param candidates candidate files
    * @return a single aggregated outcome for the store
    */
   private static DeletionOutcome deleteFiles(String store, List<Path> candidates)
   {
      boolean deletedAny = false;
      List<String> failures = new ArrayList<>();
      for(Path file : candidates)
      {
         try
         {
            deletedAny |= SecureFiles.deleteVerified(file);
         }
         catch(IOException | RuntimeException e)
         {
            failures.add(file.getFileName() + ": " + e.getMessage());
         }
      }
      if(!failures.isEmpty())
      {
         return DeletionOutcome.failed(store, String.join("; ", failures));
      }
      return deletedAny ? DeletionOutcome.deleted(store) : DeletionOutcome.absent(store);
   }



   /**
    * Reads and decrypts the stored secret from the Windows DPAPI blob for the account.
    *
    * @param account safe account identifier
    * @return optional decrypted secret
    * @throws IOException if DPAPI decryption fails
    */
   private Optional<String> readWindowsDpapi(String account) throws IOException
   {
      Optional<String> encrypted = readFirstFile(candidateFiles(account, DPAPI_SUFFIX, LEGACY_DPAPI_FILE));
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
      CommandResult result = runner.run(powershell(script), encrypted.get());
      if(result.exitCode() != 0)
      {
         throw new IOException("Windows DPAPI decrypt failed: " + result.stderr().trim());
      }
      String secret = result.stdout().trim();
      return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
   }



   /**
    * Encrypts the secret with DPAPI and atomically stores the ciphertext in an owner-only file.
    *
    * @param account safe account identifier
    * @param secret  validated plaintext secret
    * @throws IOException if DPAPI encryption or the secure file write fails
    */
   private void writeWindowsDpapi(String account, String secret) throws IOException
   {
      String script =
         "Add-Type -AssemblyName System.Security; "
            + "$plain = [System.Text.Encoding]::UTF8.GetBytes([Console]::In.ReadToEnd()); "
            + "$enc = [System.Security.Cryptography.ProtectedData]::Protect("
            + "$plain, $null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
            + "[Console]::Out.Write([Convert]::ToBase64String($enc))";
      CommandResult result = runner.run(powershell(script), secret);
      if(result.exitCode() != 0)
      {
         throw new IOException("Windows DPAPI encrypt failed: " + result.stderr().trim());
      }
      String cipherText = result.stdout().trim();
      if(!BASE64.matcher(cipherText).matches())
      {
         throw new IOException("Windows DPAPI encrypt returned malformed output");
      }
      SecureFiles.writeOwnerOnlyAtomically(secretsDir, account + DPAPI_SUFFIX, cipherText.getBytes(StandardCharsets.US_ASCII));
   }



   /**
    * Builds a non-interactive PowerShell invocation for the given script.
    *
    * @param script PowerShell script text (constant; never contains user data)
    * @return command line
    */
   private static List<String> powershell(String script)
   {
      return List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script);
   }



   /**
    * Reads a secret for the account from macOS Keychain.
    *
    * @param account safe account identifier
    * @return optional secret value (empty when the item does not exist)
    * @throws IOException if {@code security} fails for any reason other than "item not found"
    */
   private Optional<String> readMacOsKeychain(String account) throws IOException
   {
      CommandResult result = runner.run(
         List.of(SECURITY_BIN, "find-generic-password", "-s", SERVICE_NAME, "-a", account, "-w"),
         null
      );
      if(result.exitCode() == MACOS_ITEM_NOT_FOUND)
      {
         return Optional.empty();
      }
      if(result.exitCode() != 0)
      {
         throw new IOException("macOS Keychain read failed (exit " + result.exitCode() + "): " + result.stderr().trim());
      }
      String secret = result.stdout().trim();
      return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
   }



   /**
    * Writes or updates a secret in macOS Keychain via {@code security -i} stdin and verifies it by reading back.
    *
    * @param account safe account identifier
    * @param secret  validated secret
    * @throws IOException if writing to Keychain fails or cannot be verified
    */
   private void writeMacOsKeychain(String account, String secret) throws IOException
   {
      String command = buildSecurityAddCommand(account, secret);
      CommandResult result = runner.run(List.of(SECURITY_BIN, "-i"), command);
      if(result.exitCode() != 0)
      {
         throw new IOException("macOS Keychain write failed: " + result.stderr().trim());
      }
      Optional<String> stored = readMacOsKeychain(account);
      if(stored.isEmpty() || !stored.get().equals(secret))
      {
         throw new IOException("macOS Keychain write could not be verified: " + result.stderr().trim());
      }
   }



   /**
    * Removes the keychain item for the account and verifies that it is gone.
    *
    * @param account safe account identifier
    * @return deletion outcome (DELETED, ABSENT, or FAILED)
    */
   private DeletionOutcome deleteMacOsKeychain(String account)
   {
      try
      {
         CommandResult result = runner.run(
            List.of(SECURITY_BIN, "delete-generic-password", "-s", SERVICE_NAME, "-a", account),
            null
         );
         DeletionOutcome.Status status = classifyMacOsDeleteExit(result.exitCode());
         if(status == DeletionOutcome.Status.ABSENT)
         {
            return DeletionOutcome.absent(STORE_KEYCHAIN);
         }
         if(status == DeletionOutcome.Status.FAILED)
         {
            return DeletionOutcome.failed(
               STORE_KEYCHAIN, "security exited " + result.exitCode() + ": " + result.stderr().trim()
            );
         }
         CommandResult verify = runner.run(
            List.of(SECURITY_BIN, "find-generic-password", "-s", SERVICE_NAME, "-a", account),
            null
         );
         if(verify.exitCode() == MACOS_ITEM_NOT_FOUND)
         {
            return DeletionOutcome.deleted(STORE_KEYCHAIN);
         }
         if(verify.exitCode() == 0)
         {
            return DeletionOutcome.failed(STORE_KEYCHAIN, "credential still present after deletion");
         }
         return DeletionOutcome.failed(
            STORE_KEYCHAIN, "removal could not be verified (exit " + verify.exitCode() + "): " + verify.stderr().trim()
         );
      }
      catch(IOException e)
      {
         return DeletionOutcome.failed(STORE_KEYCHAIN, e.getMessage());
      }
   }



   /**
    * Reads a secret from Linux Secret Service.
    *
    * @param account safe account identifier
    * @return optional secret value
    * @throws IOException if Secret Service is unavailable or the lookup fails
    */
   private Optional<String> readLinuxSecretService(String account) throws IOException
   {
      try
      {
         return lookupSecretService(account);
      }
      catch(CommandUnavailableException e)
      {
         throw new IOException(SECRET_TOOL_GUIDANCE, e);
      }
   }



   /**
    * Looks up a secret with {@code secret-tool lookup}, distinguishing "not found" from errors.
    *
    * @param account safe account identifier
    * @return optional secret value
    * @throws CommandUnavailableException if {@code secret-tool} cannot be started
    * @throws IOException                 if the lookup reports an error
    */
   private Optional<String> lookupSecretService(String account) throws IOException
   {
      CommandResult result = runner.run(
         List.of(SECRET_TOOL_BIN, "lookup", "service", SERVICE_NAME, "account", account),
         null
      );
      if(result.exitCode() == 0)
      {
         String secret = result.stdout().trim();
         return secret.isEmpty() ? Optional.empty() : Optional.of(secret);
      }
      if(result.stderr().isBlank() && result.stdout().isBlank())
      {
         // secret-tool exits 1 with no output when no matching item exists.
         return Optional.empty();
      }
      throw new IOException("Linux Secret Service lookup failed (exit " + result.exitCode() + "): " + result.stderr().trim());
   }



   /**
    * Writes a secret to Linux Secret Service (secret passed on stdin, never argv).
    *
    * @param account safe account identifier
    * @param secret  validated secret
    * @throws IOException if Secret Service is unavailable or writing fails
    */
   private void writeLinuxSecretService(String account, String secret) throws IOException
   {
      CommandResult result;
      try
      {
         result = runner.run(
            List.of(SECRET_TOOL_BIN, "store", "--label=qctl API key", "service", SERVICE_NAME, "account", account),
            secret
         );
      }
      catch(CommandUnavailableException e)
      {
         throw new IOException(SECRET_TOOL_GUIDANCE, e);
      }
      if(result.exitCode() != 0)
      {
         throw new IOException("Linux Secret Service write failed: " + result.stderr().trim());
      }
   }



   /**
    * Removes the account's secret from Linux Secret Service and verifies removal.
    *
    * <p>If {@code secret-tool} is not installed, the result is ABSENT (with a note) when the
    * explicit restricted-file store is in use, and FAILED otherwise because the configured store
    * could not be checked.</p>
    *
    * @param account safe account identifier
    * @return deletion outcome
    */
   private DeletionOutcome deleteLinuxSecretService(String account)
   {
      try
      {
         if(lookupSecretService(account).isEmpty())
         {
            return DeletionOutcome.absent(STORE_SECRET_SERVICE);
         }
         CommandResult result = runner.run(
            List.of(SECRET_TOOL_BIN, "clear", "service", SERVICE_NAME, "account", account),
            null
         );
         if(result.exitCode() != 0)
         {
            return DeletionOutcome.failed(
               STORE_SECRET_SERVICE, "secret-tool clear exited " + result.exitCode() + ": " + result.stderr().trim()
            );
         }
         if(lookupSecretService(account).isPresent())
         {
            return DeletionOutcome.failed(STORE_SECRET_SERVICE, "credential still present after deletion");
         }
         return DeletionOutcome.deleted(STORE_SECRET_SERVICE);
      }
      catch(CommandUnavailableException e)
      {
         if(allowRestrictedFileFallback)
         {
            return DeletionOutcome.absent(STORE_SECRET_SERVICE, "secret-tool not installed");
         }
         return DeletionOutcome.failed(STORE_SECRET_SERVICE, "secret-tool is not installed; removal could not be verified");
      }
      catch(IOException e)
      {
         return DeletionOutcome.failed(STORE_SECRET_SERVICE, e.getMessage());
      }
   }



   /**
    * Reads the secret from the owner-only restricted fallback file.
    *
    * @param account safe account identifier
    * @return optional secret value
    * @throws IOException if the file is a symlink or cannot be read
    */
   private Optional<String> readRestrictedFile(String account) throws IOException
   {
      return readFirstFile(candidateFiles(account, SECRET_SUFFIX, LEGACY_RESTRICTED_FILE));
   }



   /**
    * Escapes and quotes a value for {@code /usr/bin/security -i} command input.
    *
    * @param value raw string value (already free of control characters)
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
    * @throws CommandUnavailableException if the helper executable cannot be started
    * @throws IOException                 if the process times out or is interrupted
    */
   private static CommandResult runProcess(List<String> command, String stdin) throws IOException
   {
      Process process;
      try
      {
         process = new ProcessBuilder(command).start();
      }
      catch(IOException e)
      {
         throw new CommandUnavailableException("Cannot start credential helper " + command.get(0) + ": " + e.getMessage(), e);
      }
      try(OutputStream os = process.getOutputStream())
      {
         if(stdin != null)
         {
            os.write(stdin.getBytes(StandardCharsets.UTF_8));
         }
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



   /**
    * Supported host platforms.
    */
   enum Platform
   {
      WINDOWS,
      MACOS,
      LINUX
   }



   /**
    * Executes OS credential helper commands (injectable for tests).
    */
   @FunctionalInterface
   interface CommandRunner
   {
      /**
       * Runs a command to completion.
       *
       * @param command executable and arguments
       * @param stdin   optional standard input (may be {@code null})
       * @return exit code and captured output
       * @throws CommandUnavailableException if the executable cannot be started
       * @throws IOException                 on timeout, interruption, or I/O failure
       */
      CommandResult run(List<String> command, String stdin) throws IOException;
   }



   /**
    * Captured result of a credential helper invocation.
    *
    * @param exitCode process exit code
    * @param stdout   standard output
    * @param stderr   standard error
    */
   record CommandResult(int exitCode, String stdout, String stderr)
   {
   }



   /**
    * Signals that a credential helper executable is not installed or cannot be started.
    */
   static final class CommandUnavailableException extends IOException
   {
      private static final long serialVersionUID = 1L;



      /**
       * Creates the exception.
       *
       * @param message description
       * @param cause   underlying start failure (may be {@code null})
       */
      CommandUnavailableException(String message, Throwable cause)
      {
         super(message, cause);
      }
   }
}
