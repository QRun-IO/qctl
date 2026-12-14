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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/**
 * Tests for {@link TokenStore} origin binding, env override, legacy migration, and validation (A-9, A-10, A-16).
 */
class TokenStoreTest
{
   private static final ManagementOrigin ORIGIN_A = ManagementOrigin.parse("https://a.qrun.test");
   private static final ManagementOrigin ORIGIN_B = ManagementOrigin.parse("https://b.qrun.test");

   @TempDir
   Path tmp;



   @Test
   void stored_key_is_bound_to_its_origin_and_never_returned_for_another() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      store.writeApiKey(ORIGIN_A, "  key-a  ");
      assertThat(backend.data).containsOnlyKeys(ORIGIN_A.accountId()).containsValue("key-a");
      assertThat(store.readApiKey(ORIGIN_A)).contains("key-a");
      assertThat(store.readApiKey(ManagementOrigin.parse("HTTPS://A.QRUN.TEST:443/"))).contains("key-a");
      assertThat(store.readApiKey(ORIGIN_B)).isEmpty();
      assertThat(store.readApiKey(ManagementOrigin.parse("https://a.qrun.test:8443"))).isEmpty();

      ResolvedCredential resolved = store.resolve(ORIGIN_A);
      assertThat(resolved.source()).isEqualTo(ResolvedCredential.Source.STORED);
      assertThat(resolved.sourceLabel()).isEqualTo(InMemorySecretBackend.NAME);
      assertThat(resolved.toString()).doesNotContain("key-a").contains("REDACTED");
      assertThat(store.resolve(null).isPresent()).isFalse();
   }



   @Test
   void clear_removes_only_the_requested_origin() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);
      store.writeApiKey(ORIGIN_A, "key-a");
      store.writeApiKey(ORIGIN_B, "key-b");

      assertThat(store.clear(ORIGIN_A)).containsExactly(DeletionOutcome.deleted(InMemorySecretBackend.NAME));
      assertThat(store.clear(ORIGIN_A)).containsExactly(DeletionOutcome.absent(InMemorySecretBackend.NAME));
      assertThat(store.readApiKey(ORIGIN_A)).isEmpty();
      assertThat(store.readApiKey(ORIGIN_B)).contains("key-b");
   }



   @Test
   void env_api_key_overrides_stored_secret_for_any_origin_without_persisting() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> TokenStore.ENV_API_KEY.equals(k) ? " ci-env-key " : null);
      store.writeApiKey(ORIGIN_A, "stored-key");

      ResolvedCredential resolved = store.resolve(ORIGIN_A);
      assertThat(resolved.source()).isEqualTo(ResolvedCredential.Source.ENVIRONMENT);
      assertThat(resolved.key()).contains("ci-env-key");
      assertThat(resolved.sourceLabel()).isEqualTo("env:QCTL_API_KEY");
      assertThat(store.resolve(null).key()).contains("ci-env-key");
      assertThat(store.readStoredApiKey(ORIGIN_A)).contains("stored-key");
      assertThat(store.isEnvOverrideActive()).isTrue();
      assertThat(backend.data).doesNotContainValue("ci-env-key");
   }



   @Test
   void env_api_key_with_control_characters_is_reported_as_error_not_used()
   {
      TokenStore store = new TokenStore(tmp, new InMemorySecretBackend(), k -> TokenStore.ENV_API_KEY.equals(k) ? "abc\r\nX: y" : null);
      ResolvedCredential resolved = store.resolve(ORIGIN_A);
      assertThat(resolved.isPresent()).isFalse();
      assertThat(resolved.error()).contains("control characters");
      assertThat(store.isEnvOverrideActive()).isTrue();
   }



   @Test
   void legacy_tokens_json_is_migrated_unbound_and_never_sent_to_any_origin() throws Exception
   {
      Path legacy = Files.writeString(tmp.resolve("tokens.json"), "legacy-secret-key\n");
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      ResolvedCredential resolved = store.resolve(ORIGIN_A);
      assertThat(resolved.isPresent()).isFalse();
      assertThat(resolved.legacyUnboundPresent()).isTrue();
      assertThat(store.readApiKey(ORIGIN_B)).isEmpty();
      assertThat(Files.exists(legacy)).isFalse();
      assertThat(backend.data).containsExactlyEntriesOf(Map.of(SecretBackend.LEGACY_ACCOUNT, "legacy-secret-key"));
   }



   @Test
   void legacy_single_key_from_older_versions_is_not_sent_until_explicitly_bound() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      backend.write(SecretBackend.LEGACY_ACCOUNT, "old-key");
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      assertThat(store.readApiKey(ORIGIN_A)).isEmpty();
      assertThat(store.hasLegacyCredential()).isTrue();

      List<DeletionOutcome> cleanup = store.bindLegacyCredential(ORIGIN_A);
      assertThat(DeletionOutcome.anyFailed(cleanup)).isFalse();
      assertThat(store.readApiKey(ORIGIN_A)).contains("old-key");
      assertThat(store.readApiKey(ORIGIN_B)).isEmpty();
      assertThat(store.hasLegacyCredential()).isFalse();
      assertThat(backend.data).containsOnlyKeys(ORIGIN_A.accountId());
   }



   @Test
   void binding_without_legacy_credential_fails()
   {
      TokenStore store = new TokenStore(tmp, new InMemorySecretBackend(), k -> null);
      assertThatThrownBy(() -> store.bindLegacyCredential(ORIGIN_A)).isInstanceOf(IOException.class);
   }



   @Test
   void legacy_tokens_json_with_control_characters_is_not_migrated() throws Exception
   {
      Path legacy = Files.writeString(tmp.resolve("tokens.json"), "abc\u0000def");
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      assertThatThrownBy(store::hasLegacyCredential).isInstanceOf(IOException.class).hasMessageContaining("control characters");
      assertThat(backend.data).isEmpty();
      assertThat(store.resolve(ORIGIN_A).legacyUnboundPresent()).isTrue();

      List<DeletionOutcome> outcomes = store.clearLegacy();
      assertThat(outcomes).contains(DeletionOutcome.deleted(TokenStore.LEGACY_PLAINTEXT_STORE));
      assertThat(Files.exists(legacy)).isFalse();
   }



   @Test
   void write_rejects_blank_and_control_character_keys_before_persistence()
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);
      assertThatThrownBy(() -> store.writeApiKey(ORIGIN_A, " ")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> store.writeApiKey(ORIGIN_A, "a\nb")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> store.writeApiKey(ORIGIN_A, "a\u007Fb")).isInstanceOf(IllegalArgumentException.class);
      assertThat(backend.data).isEmpty();
   }



   @Test
   void malformed_stored_value_and_backend_read_failure_surface_as_errors() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      backend.data.put(ORIGIN_A.accountId(), "bad\nvalue");
      backend.failReadFor.add(ORIGIN_B.accountId());
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      assertThatThrownBy(() -> store.readStoredApiKey(ORIGIN_A)).isInstanceOf(IOException.class).hasMessageContaining("malformed");
      assertThat(store.resolve(ORIGIN_A).error()).contains("malformed");
      assertThat(store.resolve(ORIGIN_B).error()).contains("simulated read failure");
      assertThat(store.readApiKey(ORIGIN_B)).isEmpty();
   }



   @Test
   void clear_legacy_reports_every_store_independently() throws Exception
   {
      InMemorySecretBackend backend = new InMemorySecretBackend();
      backend.failDeleteFor.add(SecretBackend.LEGACY_ACCOUNT);
      Files.writeString(tmp.resolve("tokens.json"), "x\u0001");
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      List<DeletionOutcome> outcomes = store.clearLegacy();
      assertThat(outcomes).hasSize(2);
      assertThat(outcomes.get(0).status()).isEqualTo(DeletionOutcome.Status.FAILED);
      assertThat(outcomes.get(1)).isEqualTo(DeletionOutcome.deleted(TokenStore.LEGACY_PLAINTEXT_STORE));
   }



   @Test
   void deletion_outcome_and_resolved_credential_helpers()
   {
      assertThat(DeletionOutcome.failed("s", "boom").describe()).isEqualTo("s: failed (boom)");
      assertThat(DeletionOutcome.deleted("s").describe()).isEqualTo("s: deleted");
      assertThat(DeletionOutcome.absent("s", "note").detail()).isEqualTo("note");
      assertThat(DeletionOutcome.anyFailed(List.of(DeletionOutcome.deleted("a"), DeletionOutcome.absent("b")))).isFalse();
      assertThatThrownBy(() -> new ResolvedCredential(ResolvedCredential.Source.STORED, " ", "x", false, null))
         .isInstanceOf(IllegalArgumentException.class);
   }
}
