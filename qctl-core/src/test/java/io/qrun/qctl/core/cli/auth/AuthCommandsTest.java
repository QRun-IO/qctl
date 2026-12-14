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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.qrun.qctl.core.auth.InMemorySecretBackend;
import io.qrun.qctl.core.auth.ManagementOrigin;
import io.qrun.qctl.core.auth.SecretBackend;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.http.ApiClient;
import io.qrun.qctl.shared.ExitCodes;
import io.qrun.qctl.shared.api.ProblemDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;


/**
 * Tests for the auth login / logout / whoami commands (A-9, A-16, A-17, A-21).
 */
class AuthCommandsTest
{
   private static final String           URL_A    = "https://api.qrun.test";
   private static final ManagementOrigin ORIGIN_A = ManagementOrigin.parse(URL_A);
   private static final ManagementOrigin ORIGIN_B = ManagementOrigin.parse("https://other.qrun.test");

   @TempDir
   Path tmp;

   private InMemorySecretBackend backend;
   private Map<String, String>   envVars;
   private TokenStore            store;
   private List<String>          clientKeys;
   private List<URI>             calledUris;



   @BeforeEach
   void setUp()
   {
      backend = new InMemorySecretBackend();
      envVars = new HashMap<>();
      store = new TokenStore(tmp, backend, envVars::get);
      clientKeys = new ArrayList<>();
      calledUris = new ArrayList<>();
   }



   // ---------------------------------------------------------------------
   // login
   // ---------------------------------------------------------------------

   @Test
   void login_stores_key_bound_to_origin_without_plaintext_tokens_json() throws Exception
   {
      TestLogin cmd = new TestLogin();
      cmd.apiKey = "abc";
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(r.out).contains("API key stored for https://api.qrun.test");
      assertThat(store.readApiKey(ORIGIN_A)).contains("abc");
      assertThat(store.readApiKey(ORIGIN_B)).isEmpty();
      assertThat(Files.exists(tmp.resolve("tokens.json"))).isFalse();
   }



   @Test
   void login_requires_a_secure_origin_and_valid_key()
   {
      TestLogin noOrigin = new TestLogin();
      noOrigin.apiKey = "abc";
      assertThat(run(noOrigin).exit).isEqualTo(ExitCodes.USAGE);

      TestLogin insecure = new TestLogin();
      insecure.apiKey = "abc";
      insecure.apiUrl = "http://api.qrun.test";
      Result r = run(insecure);
      assertThat(r.exit).isEqualTo(ExitCodes.USAGE);
      assertThat(r.err).contains("https");

      TestLogin injected = new TestLogin();
      injected.apiKey = "abc\ndelete-keychain";
      injected.apiUrl = URL_A;
      assertThat(run(injected).exit).isEqualTo(ExitCodes.VALIDATION);
      assertThat(backend.data).isEmpty();

      TestLogin stub = new TestLogin();
      assertThat(run(stub).out).contains("device code flow stub");
   }



   @Test
   void login_uses_qctl_api_url_env_and_binds_legacy_credential_explicitly() throws Exception
   {
      backend.write(SecretBackend.LEGACY_ACCOUNT, "old-key");
      envVars.put(ManagementOrigin.ENV_API_URL, URL_A);
      TestLogin cmd = new TestLogin();
      cmd.bindLegacy = true;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(r.out).contains("legacy credential bound to https://api.qrun.test");
      assertThat(store.readApiKey(ORIGIN_A)).contains("old-key");
      assertThat(backend.data).doesNotContainKey(SecretBackend.LEGACY_ACCOUNT);
   }



   // ---------------------------------------------------------------------
   // logout
   // ---------------------------------------------------------------------

   @Test
   void logout_revokes_stored_origin_credential_and_clears_all_local_copies() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      Files.writeString(tmp.resolve("tokens.json"), "legacy");
      TestLogout cmd = new TestLogout(Behavior.OK);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(clientKeys).containsExactly("abc");
      assertThat(calledUris).containsExactly(URI.create("https://api.qrun.test/v1/auth/logout"));
      assertThat(r.out).contains("remote: revoked").contains("local: removed").contains("in-memory-test: deleted");
      assertThat(store.readApiKey(ORIGIN_A)).isEmpty();
      assertThat(Files.exists(tmp.resolve("tokens.json"))).isFalse();
      assertThat(backend.data).isEmpty();
   }



   @Test
   void logout_preserves_local_cleanup_on_remote_failure_and_returns_distinct_exit_code() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout cmd = new TestLogout(Behavior.IO_ERROR);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isEqualTo(ExitCodes.PARTIAL_REMOTE_FAILURE);
      assertThat(r.out).contains("remote: failed").contains("connection refused").contains("local: removed");
      assertThat(r.err).contains("remote revocation FAILED");
      assertThat(store.readApiKey(ORIGIN_A)).isEmpty();
   }



   @Test
   void logout_reports_actual_http_status_on_server_error() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout cmd = new TestLogout(Behavior.HTTP_503);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isEqualTo(ExitCodes.PARTIAL_REMOTE_FAILURE);
      assertThat(r.out).contains("HTTP 503");
   }



   @Test
   void logout_treats_401_as_already_invalid_not_failure() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout cmd = new TestLogout(Behavior.HTTP_401);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(r.out).contains("remote: already_invalid");
   }



   @Test
   void logout_returns_local_cleanup_failure_when_a_store_cannot_be_cleaned() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      backend.failDeleteFor.add(ORIGIN_A.accountId());
      TestLogout cmd = new TestLogout(Behavior.OK);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isEqualTo(ExitCodes.LOCAL_CLEANUP_FAILURE);
      assertThat(r.out).contains("remote: revoked").contains("local: failed").contains("simulated delete failure");
      assertThat(r.err).contains("local credential cleanup FAILED");
   }



   @Test
   void logout_with_env_override_revokes_only_the_stored_credential_and_reports_the_override() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "stored-key");
      envVars.put(TokenStore.ENV_API_KEY, "env-key");
      TestLogout cmd = new TestLogout(Behavior.OK);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(clientKeys).containsExactly("stored-key");
      assertThat(r.out).contains("env-override: true").contains("QCTL_API_KEY is set; it was not revoked");
      assertThat(store.readStoredApiKey(ORIGIN_A)).isEmpty();
   }



   @Test
   void logout_with_env_override_and_no_stored_credential_never_revokes_the_env_key()
   {
      envVars.put(TokenStore.ENV_API_KEY, "env-key");
      TestLogout cmd = new TestLogout(Behavior.OK);
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(clientKeys).isEmpty();
      assertThat(r.out).contains("remote: skipped").contains("no stored credential");
   }



   @Test
   void logout_rejects_insecure_origin_without_sending_or_deleting_anything() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout cmd = new TestLogout(Behavior.OK);
      cmd.apiUrl = "http://api.qrun.test";
      Result r = run(cmd);

      assertThat(r.exit).isEqualTo(ExitCodes.USAGE);
      assertThat(clientKeys).isEmpty();
      assertThat(store.readApiKey(ORIGIN_A)).contains("abc");
   }



   @Test
   void logout_local_only_and_unconfigured_origin_paths() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout localOnly = new TestLogout(Behavior.OK);
      localOnly.apiUrl = URL_A;
      localOnly.localOnly = true;
      Result r = run(localOnly);
      assertThat(r.exit).isZero();
      assertThat(clientKeys).isEmpty();
      assertThat(r.out).contains("remote: skipped").contains("--local-only");
      assertThat(store.readApiKey(ORIGIN_A)).isEmpty();

      store.writeApiKey(ORIGIN_B, "keep");
      backend.write(SecretBackend.LEGACY_ACCOUNT, "legacy");
      Result noOrigin = run(new TestLogout(Behavior.OK));
      assertThat(noOrigin.exit).isZero();
      assertThat(noOrigin.out).contains("origin: none").contains("only legacy unbound credentials were removed");
      assertThat(backend.data).containsOnlyKeys(ORIGIN_B.accountId());
   }



   @Test
   @SuppressWarnings("unchecked")
   void logout_json_output_reports_separate_local_and_remote_outcomes() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestLogout cmd = new TestLogout(Behavior.IO_ERROR);
      cmd.apiUrl = URL_A;
      cmd.output = "json";
      Result r = run(cmd);

      Map<String, Object> json = new ObjectMapper().readValue(r.out.trim(), Map.class);
      assertThat(json).containsEntry("origin", "https://api.qrun.test")
         .containsEntry("remote", "failed")
         .containsEntry("local", "removed")
         .containsEntry("exit-code", ExitCodes.PARTIAL_REMOTE_FAILURE);
      List<Map<String, Object>> stores = (List<Map<String, Object>>) json.get("local-stores");
      assertThat(stores).extracting(m -> m.get("status")).contains("deleted");
      assertThat(r.out).doesNotContain("abc\"");
   }



   @Test
   void logout_exit_code_precedence()
   {
      assertThat(LogoutCommand.exitCodeFor(false, LogoutCommand.RemoteStatus.REVOKED)).isEqualTo(ExitCodes.SUCCESS);
      assertThat(LogoutCommand.exitCodeFor(false, LogoutCommand.RemoteStatus.SKIPPED)).isEqualTo(ExitCodes.SUCCESS);
      assertThat(LogoutCommand.exitCodeFor(false, LogoutCommand.RemoteStatus.FAILED)).isEqualTo(ExitCodes.PARTIAL_REMOTE_FAILURE);
      assertThat(LogoutCommand.exitCodeFor(true, LogoutCommand.RemoteStatus.FAILED)).isEqualTo(ExitCodes.LOCAL_CLEANUP_FAILURE);
      assertThat(LogoutCommand.exitCodeFor(true, LogoutCommand.RemoteStatus.REVOKED)).isEqualTo(ExitCodes.LOCAL_CLEANUP_FAILURE);
   }



   // ---------------------------------------------------------------------
   // whoami
   // ---------------------------------------------------------------------

   @Test
   void whoami_offline_and_unconfigured_origin_never_claim_verification() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestWhoami offline = new TestWhoami(Map.of("email", "ops@qrun.test"));
      offline.apiUrl = URL_A;
      offline.offline = true;
      Result r = run(offline);
      assertThat(r.exit).isZero();
      assertThat(r.out).contains("source: in-memory-test").contains("status: unverified");
      assertThat(clientKeys).isEmpty();

      Result unconfigured = run(new TestWhoami(Map.of("email", "ops@qrun.test")));
      assertThat(unconfigured.exit).isEqualTo(ExitCodes.AUTH);
      assertThat(unconfigured.out).contains("status: unauthenticated").contains("bound to a management origin");
   }



   @Test
   void whoami_verifies_identity_against_the_bound_origin() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestWhoami cmd = new TestWhoami(Map.of("email", "ops@qrun.test", "sub", "u-1"));
      cmd.apiUrl = URL_A + "/";
      Result r = run(cmd);

      assertThat(r.exit).isZero();
      assertThat(r.out).contains("origin: https://api.qrun.test").contains("status: verified").contains("identity: ops@qrun.test");
      assertThat(clientKeys).containsExactly("abc");
      assertThat(calledUris).containsExactly(URI.create("https://api.qrun.test/v1/auth/whoami"));
   }



   @Test
   void whoami_never_sends_origin_a_key_to_origin_b() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "key-for-a");
      TestWhoami cmd = new TestWhoami(Map.of("email", "x@y"));
      cmd.apiUrl = "https://other.qrun.test";
      Result r = run(cmd);

      assertThat(r.exit).isEqualTo(ExitCodes.AUTH);
      assertThat(r.out).contains("api-key: not set").contains("status: unauthenticated");
      assertThat(clientKeys).isEmpty();
   }



   @Test
   void whoami_rejects_insecure_and_credential_bearing_urls_before_contacting_anything() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      for(String url : List.of("http://api.qrun.test", "https://user:pw@api.qrun.test", "ftp://api.qrun.test"))
      {
         TestWhoami cmd = new TestWhoami(Map.of("email", "x@y"));
         cmd.apiUrl = url;
         Result r = run(cmd);
         assertThat(r.exit).as(url).isEqualTo(ExitCodes.USAGE);
         assertThat(r.out).contains("invalid management API URL");
      }
      envVars.put(ManagementOrigin.ENV_API_URL, "http://evil.example");
      assertThat(run(new TestWhoami(Map.of("email", "x@y"))).exit).isEqualTo(ExitCodes.USAGE);
      assertThat(clientKeys).isEmpty();
   }



   @Test
   void whoami_allows_plain_http_to_loopback() throws Exception
   {
      ManagementOrigin local = ManagementOrigin.parse("http://localhost:4010");
      store.writeApiKey(local, "dev-key");
      TestWhoami cmd = new TestWhoami(Map.of("sub", "dev"));
      cmd.apiUrl = "http://localhost:4010";
      Result r = run(cmd);
      assertThat(r.exit).isZero();
      assertThat(r.out).contains("identity: dev");
      assertThat(calledUris).containsExactly(URI.create("http://localhost:4010/v1/auth/whoami"));
   }



   @Test
   void whoami_requires_non_blank_identity_before_reporting_verified() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      List<Map<String, Object>> bad = List.of(
         Map.of(),
         Map.of("email", "   "),
         Map.of("sub", 42),
         Map.of("email", "evil\u001b[2Jx"),
         Map.of("name", "no identity field")
      );
      for(Map<String, Object> body : bad)
      {
         TestWhoami cmd = new TestWhoami(body);
         cmd.apiUrl = URL_A;
         Result r = run(cmd);
         assertThat(r.exit).as(body.toString()).isEqualTo(ExitCodes.GENERIC);
         assertThat(r.out).doesNotContain("status: verified").contains("missing a non-blank identity field");
      }
      TestWhoami nullBody = new TestWhoami(null);
      nullBody.apiUrl = URL_A;
      assertThat(run(nullBody).out).doesNotContain("status: verified");
   }



   @Test
   void whoami_uses_actual_http_status_not_problem_json() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");

      // Body claims 200 / omits status, transport says 401.
      TestWhoami unauthorized = new TestWhoami(apiError(401, 200));
      unauthorized.apiUrl = URL_A;
      Result r401 = run(unauthorized);
      assertThat(r401.exit).isEqualTo(ExitCodes.AUTH);
      assertThat(r401.out).contains("invalid or expired (HTTP 401)").contains("http-status: 401");

      TestWhoami forbidden = new TestWhoami(apiError(403, null));
      forbidden.apiUrl = URL_A;
      assertThat(run(forbidden).out).contains("forbidden (HTTP 403");

      // Body claims 401, transport says 500 -> must not be reported as invalid credential.
      TestWhoami serverError = new TestWhoami(apiError(500, 401));
      serverError.apiUrl = URL_A;
      Result r500 = run(serverError);
      assertThat(r500.out).contains("verification failed (HTTP 500)").doesNotContain("invalid or expired");
      assertThat(r500.exit).isEqualTo(ExitCodes.NETWORK);
   }



   @Test
   void whoami_reports_unreachable_server_and_store_errors() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestWhoami unreachable = new TestWhoami(new IOException("connect timed out"));
      unreachable.apiUrl = URL_A;
      Result r = run(unreachable);
      assertThat(r.exit).isEqualTo(ExitCodes.NETWORK);
      assertThat(r.out).contains("server unreachable").contains("connect timed out");

      backend.failReadFor.add(ORIGIN_A.accountId());
      TestWhoami storeError = new TestWhoami(Map.of("email", "x@y"));
      storeError.apiUrl = URL_A;
      Result err = run(storeError);
      assertThat(err.exit).isEqualTo(ExitCodes.GENERIC);
      assertThat(err.out).contains("status: error").contains("simulated read failure");
   }



   @Test
   void whoami_reports_env_override_and_legacy_credential_notes() throws Exception
   {
      backend.write(SecretBackend.LEGACY_ACCOUNT, "legacy");
      envVars.put(TokenStore.ENV_API_KEY, "env-key");
      TestWhoami cmd = new TestWhoami(Map.of("email", "ci@qrun.test"));
      cmd.apiUrl = URL_A;
      Result r = run(cmd);

      assertThat(r.out).contains("source: env:QCTL_API_KEY").contains("environment override is active")
         .contains("legacy credential not bound").contains("--bind-legacy");
      assertThat(clientKeys).containsExactly("env-key");
   }



   @Test
   @SuppressWarnings("unchecked")
   void whoami_json_output() throws Exception
   {
      store.writeApiKey(ORIGIN_A, "abc");
      TestWhoami cmd = new TestWhoami(Map.of("email", "ops@qrun.test"));
      cmd.apiUrl = URL_A;
      cmd.output = "JSON";
      Result r = run(cmd);

      Map<String, Object> json = new ObjectMapper().readValue(r.out.trim(), Map.class);
      assertThat(json).containsEntry("status", "verified")
         .containsEntry("identity", "ops@qrun.test")
         .containsEntry("api-key", "set")
         .containsEntry("origin", "https://api.qrun.test");
      assertThat(r.out).doesNotContain("abc");
   }



   @Test
   void identity_extraction_and_format_resolution()
   {
      assertThat(WhoamiCommand.extractIdentity(Map.of("sub", "s", "email", "e@x"))).contains("e@x");
      assertThat(WhoamiCommand.extractIdentity(Map.of("user", " u "))).contains("u");
      assertThat(WhoamiCommand.extractIdentity(Map.of("email", "x".repeat(400)))).isEmpty();
      assertThat(WhoamiCommand.extractIdentity(null)).isEmpty();
      assertThat(AuthReport.resolveFormat(null, null)).isEqualTo("text");
      assertThat(AuthReport.resolveFormat("Json", null)).isEqualTo("json");
      assertThat(AuthReport.resolveFormat("yaml", null)).isEqualTo("text");
   }



   // ---------------------------------------------------------------------
   // helpers
   // ---------------------------------------------------------------------

   /**
    * Builds an ApiException whose transport status and problem-body status can differ.
    */
   private static ApiClient.ApiException apiError(int httpStatus, Integer bodyStatus)
   {
      ProblemDetail pd = new ProblemDetail();
      pd.status = bodyStatus;
      pd.title = "Problem";
      pd.detail = "detail";
      return new ApiClient.ApiException(pd, ApiClient.exitCodeForStatus(httpStatus), httpStatus);
   }



   /**
    * Runs a command capturing stdout, stderr, and its exit code.
    */
   private static Result run(Callable<Integer> command)
   {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      PrintStream origOut = System.out;
      PrintStream origErr = System.err;
      try
      {
         System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
         System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
         int exit = command.call();
         return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
      }
      catch(Exception e)
      {
         throw new AssertionError(e);
      }
      finally
      {
         System.setOut(origOut);
         System.setErr(origErr);
      }
   }



   private record Result(int exit, String out, String err)
   {
   }



   private enum Behavior
   {
      OK,
      IO_ERROR,
      HTTP_503,
      HTTP_401
   }



   private final class TestLogin extends LoginCommand
   {
      @Override
      protected TokenStore createStore()
      {
         return store;
      }



      @Override
      protected String env(String name)
      {
         return envVars.get(name);
      }
   }



   private final class TestLogout extends LogoutCommand
   {
      private final Behavior behavior;



      TestLogout(Behavior behavior)
      {
         this.behavior = behavior;
      }



      @Override
      protected TokenStore createStore()
      {
         return store;
      }



      @Override
      protected String env(String name)
      {
         return envVars.get(name);
      }



      @Override
      protected ApiClient createApiClient(String key)
      {
         clientKeys.add(key);
         return new ApiClient(Duration.ofSeconds(5L))
         {
            @Override
            public <T> T postJson(URI uri, Object body, Class<T> type) throws IOException, ApiException
            {
               calledUris.add(uri);
               if(behavior == Behavior.IO_ERROR)
               {
                  throw new IOException("connection refused");
               }
               if(behavior == Behavior.HTTP_503)
               {
                  throw apiError(503, null);
               }
               if(behavior == Behavior.HTTP_401)
               {
                  throw apiError(401, null);
               }
               return null;
            }
         };
      }
   }



   private final class TestWhoami extends WhoamiCommand
   {
      private final Object response;



      TestWhoami(Object response)
      {
         this.response = response;
      }



      @Override
      protected TokenStore createStore()
      {
         return store;
      }



      @Override
      protected String env(String name)
      {
         return envVars.get(name);
      }



      @Override
      protected ApiClient createApiClient(String key)
      {
         clientKeys.add(key);
         return new ApiClient(Duration.ofSeconds(5L))
         {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T getJson(URI uri, Class<T> type) throws IOException, ApiException
            {
               calledUris.add(uri);
               if(response instanceof ApiException e)
               {
                  throw e;
               }
               if(response instanceof IOException e)
               {
                  throw e;
               }
               return (T) response;
            }
         };
      }
   }
}
