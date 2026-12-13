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

package io.qrun.qctl.core.cli.auth;


import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import io.qrun.qctl.core.auth.SecretBackend;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.http.ApiClient;
import io.qrun.qctl.shared.api.ProblemDetail;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


class AuthCommandsTest
{
   @Test
   void login_with_api_key_writes_protected_store_not_plaintext_tokens_json() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-auth");
      InMemoryBackend backend = new InMemoryBackend();
      TokenStore store = new TokenStore(tmp, backend, k -> null);

      class TestLogin extends LoginCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }
      }

      String s = captureStdout(() -> {
         TestLogin cmd = new TestLogin();
         cmd.apiKey = "abc";
         cmd.run();
      });
      assertThat(s).contains("API key stored");
      assertThat(store.readApiKey()).contains("abc");
      assertThat(Files.exists(tmp.resolve("tokens.json"))).isFalse();
   }

   @Test
   void logout_revokes_remotely_when_api_url_configured_and_clears_store() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-auth-logout");
      TokenStore store = new TokenStore(tmp, new InMemoryBackend(), k -> null);
      store.writeApiKey("abc");
      final boolean[] called = {false};

      class TestLogout extends LogoutCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }

         @Override
         protected ApiClient createApiClient(String key)
         {
            return new ApiClient(Duration.ofSeconds(5L))
            {
               @Override
               public <T> T postJson(URI uri, Object body, Class<T> type)
               {
                  called[0] = true;
                  assertThat(uri.toString()).isEqualTo("https://api.qrun.test/v1/auth/logout");
                  return null;
               }
            };
         }
      }

      String s = captureStdout(() -> {
         TestLogout cmd = new TestLogout();
         cmd.apiUrl = "https://api.qrun.test";
         cmd.run();
      });
      assertThat(called[0]).isTrue();
      assertThat(s).contains("removed stored token").contains("revoked on server");
      assertThat(store.readApiKey()).isEmpty();
   }

   @Test
   void logout_warns_on_remote_revocation_failure_while_still_clearing_local_store() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-auth-logout-fail");
      TokenStore store = new TokenStore(tmp, new InMemoryBackend(), k -> null);
      store.writeApiKey("abc");

      class TestLogout extends LogoutCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }

         @Override
         protected ApiClient createApiClient(String key)
         {
            return new ApiClient(Duration.ofSeconds(5L))
            {
               @Override
               public <T> T postJson(URI uri, Object body, Class<T> type) throws IOException
               {
                  throw new IOException("connection refused");
               }
            };
         }
      }

      String s = captureStdout(() -> {
         TestLogout cmd = new TestLogout();
         cmd.apiUrl = "https://api.qrun.test";
         cmd.run();
      });
      assertThat(s).contains("warning: remote revocation failed").contains("connection refused");
      assertThat(store.readApiKey()).isEmpty();
   }

   @Test
   void whoami_distinguishes_unverified_local_credential_from_server_verified_identity_and_401() throws Exception
   {
      Path tmp = Files.createTempDirectory("qctl-auth-whoami");
      TokenStore store = new TokenStore(tmp, new InMemoryBackend(), k -> null);
      store.writeApiKey("abc");

      // 1. Offline / no API URL -> clearly unverified
      class OfflineWhoami extends WhoamiCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }

         @Override
         protected String env(String name)
         {
            return null;
         }
      }
      String offlineOut = captureStdout(() -> new OfflineWhoami().run());
      assertThat(offlineOut).contains("source: in-memory-test").contains("status: unverified");

      // 2. Verified server response
      class VerifiedWhoami extends WhoamiCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }

         @Override
         protected ApiClient createApiClient(String key)
         {
            return new ApiClient(Duration.ofSeconds(5L))
            {
               @Override
               @SuppressWarnings("unchecked")
               public <T> T getJson(URI uri, Class<T> type)
               {
                  assertThat(uri.toString()).isEqualTo("https://api.qrun.test/v1/auth/whoami");
                  return (T) Map.of("email", "ops@qrun.test");
               }
            };
         }
      }
      String verifiedOut = captureStdout(() -> {
         VerifiedWhoami cmd = new VerifiedWhoami();
         cmd.apiUrl = "https://api.qrun.test";
         cmd.run();
      });
      assertThat(verifiedOut).contains("status: verified").contains("identity: ops@qrun.test");

      // 3. Invalid/expired 401
      class UnauthorizedWhoami extends WhoamiCommand
      {
         @Override
         protected TokenStore createStore()
         {
            return store;
         }

         @Override
         protected ApiClient createApiClient(String key)
         {
            return new ApiClient(Duration.ofSeconds(5L))
            {
               @Override
               public <T> T getJson(URI uri, Class<T> type) throws ApiException
               {
                  ProblemDetail pd = new ProblemDetail();
                  pd.status = 401;
                  pd.title = "Unauthorized";
                  pd.detail = "Expired";
                  throw new ApiException(pd, 4);
               }
            };
         }
      }
      String unauthOut = captureStdout(() -> {
         UnauthorizedWhoami cmd = new UnauthorizedWhoami();
         cmd.apiUrl = "https://api.qrun.test";
         cmd.run();
      });
      assertThat(unauthOut).contains("invalid or expired (HTTP 401)");
   }

   private static String captureStdout(Runnable action)
   {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      PrintStream stdout = new PrintStream(out);
      PrintStream orig = System.out;
      try
      {
         System.setOut(stdout);
         action.run();
         return out.toString();
      }
      finally
      {
         System.setOut(orig);
      }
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
