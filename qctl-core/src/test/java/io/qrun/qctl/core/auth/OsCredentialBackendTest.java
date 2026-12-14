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
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import io.qrun.qctl.core.auth.OsCredentialBackend.CommandResult;
import io.qrun.qctl.core.auth.OsCredentialBackend.CommandRunner;
import io.qrun.qctl.core.auth.OsCredentialBackend.CommandUnavailableException;
import io.qrun.qctl.core.auth.OsCredentialBackend.Platform;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/**
 * Tests for {@link OsCredentialBackend} using a scripted fake credential-helper runner
 * (A-8 deletion outcomes, A-10 command hardening, A-11 restricted file storage).
 */
class OsCredentialBackendTest
{
   private static final String ACCOUNT = ManagementOrigin.parse("https://api.qrun.test").accountId();

   @TempDir
   Path tmp;



   // ---------------------------------------------------------------------
   // macOS Keychain
   // ---------------------------------------------------------------------

   @Test
   void macos_exit_code_classification()
   {
      assertThat(OsCredentialBackend.classifyMacOsDeleteExit(0)).isEqualTo(DeletionOutcome.Status.DELETED);
      assertThat(OsCredentialBackend.classifyMacOsDeleteExit(44)).isEqualTo(DeletionOutcome.Status.ABSENT);
      assertThat(OsCredentialBackend.classifyMacOsDeleteExit(1)).isEqualTo(DeletionOutcome.Status.FAILED);
      assertThat(OsCredentialBackend.classifyMacOsDeleteExit(51)).isEqualTo(DeletionOutcome.Status.FAILED);
   }



   @Test
   void macos_delete_success_is_verified_absent_afterwards()
   {
      ScriptedRunner runner = new ScriptedRunner().then(0, "", "").then(44, "", "item not found");
      List<DeletionOutcome> outcomes = backend(Platform.MACOS, false, runner).delete(ACCOUNT);

      assertThat(outcomes).containsExactly(DeletionOutcome.deleted(OsCredentialBackend.STORE_KEYCHAIN));
      assertThat(runner.calls.get(0)).containsExactly(
         "/usr/bin/security", "delete-generic-password", "-s", OsCredentialBackend.SERVICE_NAME, "-a", ACCOUNT);
      assertThat(runner.calls.get(1)).contains("find-generic-password");
   }



   @Test
   void macos_delete_exit_44_is_absent_without_verification()
   {
      ScriptedRunner runner = new ScriptedRunner().then(44, "", "not found");
      assertThat(backend(Platform.MACOS, false, runner).delete(ACCOUNT))
         .containsExactly(DeletionOutcome.absent(OsCredentialBackend.STORE_KEYCHAIN));
      assertThat(runner.calls).hasSize(1);
   }



   @Test
   void macos_delete_other_exit_codes_are_failures_not_swallowed()
   {
      ScriptedRunner runner = new ScriptedRunner().then(51, "", "User interaction is not allowed.");
      List<DeletionOutcome> outcomes = backend(Platform.MACOS, false, runner).delete(ACCOUNT);
      assertThat(outcomes).singleElement().satisfies(o ->
      {
         assertThat(o.status()).isEqualTo(DeletionOutcome.Status.FAILED);
         assertThat(o.detail()).contains("51").contains("User interaction is not allowed");
      });
   }



   @Test
   void macos_delete_reports_failure_when_item_survives_deletion()
   {
      ScriptedRunner runner = new ScriptedRunner().then(0, "", "").then(0, "", "");
      assertThat(backend(Platform.MACOS, false, runner).delete(ACCOUNT)).singleElement()
         .satisfies(o -> assertThat(o.detail()).contains("still present"))
         .extracting(DeletionOutcome::status).isEqualTo(DeletionOutcome.Status.FAILED);
   }



   @Test
   void macos_delete_reports_failure_when_helper_cannot_run()
   {
      ScriptedRunner runner = new ScriptedRunner().thenThrow(new IOException("timed out"));
      assertThat(backend(Platform.MACOS, false, runner).delete(ACCOUNT)).singleElement()
         .extracting(DeletionOutcome::status).isEqualTo(DeletionOutcome.Status.FAILED);
   }



   @Test
   void macos_read_distinguishes_not_found_from_errors() throws Exception
   {
      assertThat(backend(Platform.MACOS, false, new ScriptedRunner().then(44, "", "")).read(ACCOUNT)).isEmpty();
      assertThat(backend(Platform.MACOS, false, new ScriptedRunner().then(0, "the-key\n", "")).read(ACCOUNT)).contains("the-key");
      OsCredentialBackend failing = backend(Platform.MACOS, false, new ScriptedRunner().then(36, "", "locked"));
      assertThatThrownBy(() -> failing.read(ACCOUNT)).isInstanceOf(IOException.class).hasMessageContaining("locked");
   }



   @Test
   void macos_write_sends_secret_only_on_stdin_as_a_single_command_and_verifies() throws Exception
   {
      ScriptedRunner runner = new ScriptedRunner().then(0, "", "").then(0, "k\"ey\\1\n", "");
      backend(Platform.MACOS, false, runner).write(ACCOUNT, "k\"ey\\1");

      assertThat(runner.calls.get(0)).containsExactly("/usr/bin/security", "-i");
      String stdin = runner.stdins.get(0);
      assertThat(stdin).isEqualTo("add-generic-password -U -s io.qrun.qctl -a " + ACCOUNT + " -w \"k\\\"ey\\\\1\"\n");
      assertThat(stdin.chars().filter(c -> c == '\n').count()).isEqualTo(1L);
      assertThat(String.join(" ", runner.calls.get(1))).doesNotContain("k\"ey");
   }



   @Test
   void macos_write_fails_when_read_back_does_not_match()
   {
      ScriptedRunner runner = new ScriptedRunner().then(0, "", "").then(44, "", "");
      assertThatThrownBy(() -> backend(Platform.MACOS, false, runner).write(ACCOUNT, "abc"))
         .isInstanceOf(IOException.class).hasMessageContaining("verified");
   }



   @Test
   void control_characters_and_unsafe_accounts_are_rejected_before_any_command_runs()
   {
      ScriptedRunner runner = new ScriptedRunner();
      OsCredentialBackend backend = backend(Platform.MACOS, false, runner);

      assertThatThrownBy(() -> backend.write(ACCOUNT, "abc\ndelete-keychain login.keychain"))
         .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backend.write(ACCOUNT, "abc\u0000")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backend.write(ACCOUNT, "abc\u007F")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backend.write("acct -w x\nadd", "abc")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backend.write("acct with space", "abc")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backend.read("acct\r")).isInstanceOf(IllegalArgumentException.class);
      assertThat(backend.delete("bad\naccount")).singleElement()
         .extracting(DeletionOutcome::status).isEqualTo(DeletionOutcome.Status.FAILED);
      assertThatThrownBy(() -> OsCredentialBackend.buildSecurityAddCommand(ACCOUNT, "x\ry"))
         .isInstanceOf(IllegalArgumentException.class);
      assertThat(runner.calls).isEmpty();
   }



   // ---------------------------------------------------------------------
   // Linux Secret Service
   // ---------------------------------------------------------------------

   @Test
   void linux_delete_cleans_both_stores_and_verifies_secret_service_removal()
   {
      ScriptedRunner runner = new ScriptedRunner()
         .then(0, "secret\n", "")   // lookup: present
         .then(0, "", "")           // clear
         .then(1, "", "");          // lookup: absent
      List<DeletionOutcome> outcomes = backend(Platform.LINUX, false, runner).delete(ACCOUNT);

      assertThat(outcomes).containsExactly(
         DeletionOutcome.absent(OsCredentialBackend.STORE_RESTRICTED_FILE),
         DeletionOutcome.deleted(OsCredentialBackend.STORE_SECRET_SERVICE));
      assertThat(runner.calls.get(1)).containsExactly(
         "secret-tool", "clear", "service", OsCredentialBackend.SERVICE_NAME, "account", ACCOUNT);
   }



   @Test
   void linux_delete_reports_absent_failed_clear_and_surviving_item()
   {
      assertThat(backend(Platform.LINUX, false, new ScriptedRunner().then(1, "", "")).delete(ACCOUNT))
         .contains(DeletionOutcome.absent(OsCredentialBackend.STORE_SECRET_SERVICE));

      List<DeletionOutcome> clearFailed = backend(Platform.LINUX, false,
         new ScriptedRunner().then(0, "s", "").then(1, "", "dbus error")).delete(ACCOUNT);
      assertThat(DeletionOutcome.anyFailed(clearFailed)).isTrue();
      assertThat(clearFailed.get(1).detail()).contains("dbus error");

      List<DeletionOutcome> survived = backend(Platform.LINUX, false,
         new ScriptedRunner().then(0, "s", "").then(0, "", "").then(0, "s", "")).delete(ACCOUNT);
      assertThat(survived.get(1).status()).isEqualTo(DeletionOutcome.Status.FAILED);
      assertThat(survived.get(1).detail()).contains("still present");
   }



   @Test
   void linux_lookup_errors_are_failures_but_restricted_file_cleanup_still_runs() throws Exception
   {
      Path secrets = Files.createDirectories(tmp.resolve(OsCredentialBackend.SECRETS_DIR_NAME));
      Files.writeString(secrets.resolve(ACCOUNT + ".secret"), "stale");
      ScriptedRunner runner = new ScriptedRunner().then(1, "", "Cannot autolaunch D-Bus without X11 $DISPLAY");
      List<DeletionOutcome> outcomes = backend(Platform.LINUX, true, runner).delete(ACCOUNT);

      assertThat(outcomes.get(0)).isEqualTo(DeletionOutcome.deleted(OsCredentialBackend.STORE_RESTRICTED_FILE));
      assertThat(outcomes.get(1).status()).isEqualTo(DeletionOutcome.Status.FAILED);
      assertThat(Files.exists(secrets.resolve(ACCOUNT + ".secret"))).isFalse();
   }



   @Test
   void linux_missing_secret_tool_is_failure_in_secret_service_mode_and_noted_absence_in_file_mode()
   {
      ScriptedRunner missing = new ScriptedRunner().thenThrow(new CommandUnavailableException("no secret-tool", null));
      assertThat(backend(Platform.LINUX, false, missing).delete(ACCOUNT).get(1).status())
         .isEqualTo(DeletionOutcome.Status.FAILED);

      ScriptedRunner missingFileMode = new ScriptedRunner().thenThrow(new CommandUnavailableException("no secret-tool", null));
      DeletionOutcome outcome = backend(Platform.LINUX, true, missingFileMode).delete(ACCOUNT).get(1);
      assertThat(outcome.status()).isEqualTo(DeletionOutcome.Status.ABSENT);
      assertThat(outcome.detail()).contains("not installed");
   }



   @Test
   void linux_read_distinguishes_not_found_errors_and_unavailability() throws Exception
   {
      assertThat(backend(Platform.LINUX, false, new ScriptedRunner().then(1, "", "")).read(ACCOUNT)).isEmpty();
      assertThat(backend(Platform.LINUX, false, new ScriptedRunner().then(0, "v\n", "")).read(ACCOUNT)).contains("v");
      OsCredentialBackend erroring = backend(Platform.LINUX, false, new ScriptedRunner().then(1, "", "dbus failure"));
      assertThatThrownBy(() -> erroring.read(ACCOUNT)).isInstanceOf(IOException.class).hasMessageContaining("dbus failure");
      OsCredentialBackend missing = backend(Platform.LINUX, false,
         new ScriptedRunner().thenThrow(new CommandUnavailableException("missing", null)));
      assertThatThrownBy(() -> missing.read(ACCOUNT)).isInstanceOf(IOException.class).hasMessageContaining("QCTL_CREDENTIAL_STORE=file");
   }



   @Test
   void linux_write_passes_secret_on_stdin_never_in_argv() throws Exception
   {
      ScriptedRunner runner = new ScriptedRunner().then(0, "", "");
      backend(Platform.LINUX, false, runner).write(ACCOUNT, "top-secret");
      assertThat(runner.calls.get(0)).doesNotContain("top-secret").contains("store", ACCOUNT);
      assertThat(runner.stdins.get(0)).isEqualTo("top-secret");
   }



   // ---------------------------------------------------------------------
   // Linux restricted-file mode (real files)
   // ---------------------------------------------------------------------

   @Test
   void restricted_file_mode_round_trip_is_per_account_and_owner_only() throws Exception
   {
      ScriptedRunner runner = new ScriptedRunner().thenThrow(new CommandUnavailableException("no secret-tool", null));
      OsCredentialBackend backend = backend(Platform.LINUX, true, runner);
      String other = ManagementOrigin.parse("https://other.qrun.test").accountId();

      backend.write(ACCOUNT, "key-a");
      backend.write(other, "key-b");
      assertThat(backend.read(ACCOUNT)).contains("key-a");
      assertThat(backend.read(other)).contains("key-b");
      Path file = tmp.resolve(OsCredentialBackend.SECRETS_DIR_NAME).resolve(ACCOUNT + ".secret");
      assertThat(Files.readString(file)).isEqualTo("key-a");
      if(SecureFiles.isPosix(file))
      {
         assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
      }

      List<DeletionOutcome> outcomes = backend.delete(ACCOUNT);
      assertThat(outcomes.get(0)).isEqualTo(DeletionOutcome.deleted(OsCredentialBackend.STORE_RESTRICTED_FILE));
      assertThat(DeletionOutcome.anyFailed(outcomes)).isFalse();
      assertThat(backend.read(ACCOUNT)).isEmpty();
      assertThat(backend.read(other)).contains("key-b");
      assertThat(backend.backendName()).isEqualTo(OsCredentialBackend.STORE_RESTRICTED_FILE);
   }



   @Test
   void legacy_restricted_file_location_is_read_and_removed_for_the_legacy_account() throws Exception
   {
      Files.writeString(tmp.resolve("credentials.secret"), "legacy-key");
      ScriptedRunner runner = new ScriptedRunner().thenThrow(new CommandUnavailableException("no secret-tool", null));
      OsCredentialBackend backend = backend(Platform.LINUX, true, runner);

      assertThat(backend.read(SecretBackend.LEGACY_ACCOUNT)).contains("legacy-key");
      assertThat(backend.read(ACCOUNT)).isEmpty();
      assertThat(backend.delete(SecretBackend.LEGACY_ACCOUNT).get(0).status()).isEqualTo(DeletionOutcome.Status.DELETED);
      assertThat(Files.exists(tmp.resolve("credentials.secret"))).isFalse();
   }



   // ---------------------------------------------------------------------
   // Windows DPAPI (fake encryption, real files)
   // ---------------------------------------------------------------------

   @Test
   void windows_dpapi_round_trip_stores_only_ciphertext_per_account() throws Exception
   {
      OsCredentialBackend backend = backend(Platform.WINDOWS, false, new FakeDpapi());
      backend.write(ACCOUNT, "plain-key");

      Path blob = tmp.resolve(OsCredentialBackend.SECRETS_DIR_NAME).resolve(ACCOUNT + ".dpapi");
      assertThat(Files.readString(blob)).doesNotContain("plain-key");
      assertThat(backend.read(ACCOUNT)).contains("plain-key");
      assertThat(backend.read(SecretBackend.LEGACY_ACCOUNT)).isEmpty();

      assertThat(backend.delete(ACCOUNT)).containsExactly(DeletionOutcome.deleted(OsCredentialBackend.STORE_DPAPI));
      assertThat(backend.delete(ACCOUNT)).containsExactly(DeletionOutcome.absent(OsCredentialBackend.STORE_DPAPI));
      assertThat(Files.exists(blob)).isFalse();
   }



   @Test
   void windows_dpapi_failures_and_malformed_output_never_write_files()
   {
      OsCredentialBackend failing = backend(Platform.WINDOWS, false, new ScriptedRunner().then(1, "", "DPAPI error"));
      assertThatThrownBy(() -> failing.write(ACCOUNT, "k")).isInstanceOf(IOException.class).hasMessageContaining("DPAPI error");
      OsCredentialBackend malformed = backend(Platform.WINDOWS, false, new ScriptedRunner().then(0, "not base64!\n", ""));
      assertThatThrownBy(() -> malformed.write(ACCOUNT, "k")).isInstanceOf(IOException.class).hasMessageContaining("malformed");
      assertThat(Files.exists(tmp.resolve(OsCredentialBackend.SECRETS_DIR_NAME).resolve(ACCOUNT + ".dpapi"))).isFalse();
   }



   @Test
   void windows_legacy_dpapi_location_is_read_and_removed_for_the_legacy_account() throws Exception
   {
      FakeDpapi dpapi = new FakeDpapi();
      Files.writeString(tmp.resolve("credentials.dpapi"), FakeDpapi.encrypt("old-key"));
      OsCredentialBackend backend = backend(Platform.WINDOWS, false, dpapi);

      assertThat(backend.read(SecretBackend.LEGACY_ACCOUNT)).contains("old-key");
      assertThat(backend.delete(SecretBackend.LEGACY_ACCOUNT)).containsExactly(DeletionOutcome.deleted(OsCredentialBackend.STORE_DPAPI));
      assertThat(Files.exists(tmp.resolve("credentials.dpapi"))).isFalse();
   }



   @Test
   void backend_names_per_platform()
   {
      assertThat(backend(Platform.WINDOWS, false, new ScriptedRunner()).backendName()).isEqualTo("windows-dpapi");
      assertThat(backend(Platform.MACOS, false, new ScriptedRunner()).backendName()).isEqualTo("macos-keychain");
      assertThat(backend(Platform.LINUX, false, new ScriptedRunner()).backendName()).isEqualTo("linux-secret-service");
      assertThat(backend(Platform.LINUX, true, new ScriptedRunner()).backendName()).isEqualTo("linux-restricted-file");
   }



   /**
    * Creates a backend rooted at the temp directory.
    */
   private OsCredentialBackend backend(Platform platform, boolean fileMode, CommandRunner runner)
   {
      return new OsCredentialBackend(tmp, platform, fileMode, runner);
   }



   /**
    * Runner returning scripted results in order and recording every call.
    */
   private static final class ScriptedRunner implements CommandRunner
   {
      private final Deque<Object>      script = new ArrayDeque<>();
      private final List<List<String>> calls  = new ArrayList<>();
      private final List<String>       stdins = new ArrayList<>();



      ScriptedRunner then(int exit, String stdout, String stderr)
      {
         script.add(new CommandResult(exit, stdout, stderr));
         return this;
      }



      ScriptedRunner thenThrow(IOException e)
      {
         script.add(e);
         return this;
      }



      @Override
      public CommandResult run(List<String> command, String stdin) throws IOException
      {
         calls.add(List.copyOf(command));
         stdins.add(stdin);
         Object next = script.isEmpty() ? new CommandResult(1, "", "unscripted call") : script.poll();
         if(next instanceof IOException e)
         {
            // Re-arm unavailability so every subsequent call also fails the same way.
            if(script.isEmpty())
            {
               script.add(e);
            }
            throw e;
         }
         return (CommandResult) next;
      }
   }



   /**
    * Fake DPAPI: "encrypts" by reversing and base64-encoding the plaintext.
    */
   private static final class FakeDpapi implements CommandRunner
   {
      static String encrypt(String plain)
      {
         return Base64.getEncoder().encodeToString(new StringBuilder(plain).reverse().toString().getBytes(StandardCharsets.UTF_8));
      }



      @Override
      public CommandResult run(List<String> command, String stdin)
      {
         String script = command.get(command.size() - 1);
         if(script.contains("::Unprotect("))
         {
            String plain = new StringBuilder(new String(Base64.getDecoder().decode(stdin.trim()), StandardCharsets.UTF_8)).reverse().toString();
            return new CommandResult(0, plain, "");
         }
         return new CommandResult(0, encrypt(stdin) + "\r\n", "");
      }
   }
}
