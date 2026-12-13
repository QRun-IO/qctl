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


import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


class TokenStoreTest
{
   @Test
   void write_read_and_clear_api_key_uses_os_protected_store_without_plaintext_tokens_json() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-test-config");
      TokenStore store = new TokenStore(tmp);

      assertThat(store.readApiKey()).isEmpty();
      assertThat(store.readCredentialSource()).isEqualTo("none");

      store.writeApiKey("test-key");
      assertThat(store.readApiKey()).contains("test-key");
      assertThat(store.readCredentialSource()).isEqualTo(store.backendName());
      assertThat(Files.exists(tmp.resolve("tokens.json"))).isFalse();

      store.clear();
      assertThat(store.readApiKey()).isEmpty();
   }

   @Test
   void migrates_and_deletes_legacy_plaintext_tokens_json_on_first_read() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-test-migrate");
      Path legacy = tmp.resolve("tokens.json");
      Files.writeString(legacy, "legacy-secret-key");

      InMemoryBackend backend = new InMemoryBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      assertThat(store.readApiKey()).contains("legacy-secret-key");
      assertThat(Files.exists(legacy)).isFalse();
      assertThat(backend.data.values()).containsExactly("legacy-secret-key");
   }

   @Test
   void env_api_key_overrides_stored_secret_for_headless_ci() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-test-env");
      InMemoryBackend backend = new InMemoryBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> TokenStore.ENV_API_KEY.equals(k) ? "ci-env-key" : null);

      store.writeApiKey("stored-key");
      assertThat(store.readApiKey()).contains("ci-env-key");
      assertThat(store.readCredentialSource()).isEqualTo("env:QCTL_API_KEY");
   }

   private static final class InMemoryBackend implements SecretBackend
   {
      private final Map<String, String> data = new HashMap<>();

      @Override
      public Optional<String> read(String account)
      {
         return Optional.ofNullable(data.get(account));
      }

      @Override
      public void write(String account, String secret)
      {
         data.put(account, secret);
      }

      @Override
      public void delete(String account)
      {
         data.remove(account);
      }

      @Override
      public String backendName()
      {
         return "in-memory-test";
      }
   }
}
