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


import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import io.qrun.qctl.core.auth.CredentialValidation;
import io.qrun.qctl.core.auth.ManagementOrigin;
import io.qrun.qctl.core.auth.ResolvedCredential;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.http.ApiClient;
import io.qrun.qctl.core.sys.SystemPaths;
import io.qrun.qctl.shared.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;


/**
 * Reports the credential qctl would send to a management origin and verifies it against the server.
 *
 * <p>Only {@code https} origins (or plain {@code http} to explicit loopback hosts) are contacted,
 * and only the credential bound to that exact origin (or the {@code QCTL_API_KEY} override) is sent.
 * {@code verified} is reported only when the server answers 2xx with a non-blank identity field;
 * HTTP error statuses are taken from the actual response, never from the problem JSON body.</p>
 *
 * @since 0.1.0
 */
@Command(name = "whoami", description = "Show current credential status and verify identity against the management API")
public class WhoamiCommand implements Callable<Integer>
{
   static final String       WHOAMI_PATH     = "/v1/auth/whoami";
   static final List<String> IDENTITY_FIELDS = List.of("email", "sub", "user");

   private static final Duration TIMEOUT           = Duration.ofSeconds(15L);
   private static final int      HTTP_UNAUTHORIZED = 401;
   private static final int      HTTP_FORBIDDEN    = 403;
   private static final int      MAX_IDENTITY_LEN  = 320;

   @Option(names = "--api-url", description = "Management API base URL to verify identity (default: QCTL_API_URL)")
   String apiUrl;

   @Option(names = "--offline", description = "Check local credential presence only without contacting the server")
   boolean offline;

   @Option(names = "--output", description = "Output format: text|json (default: global --output)")
   String output;

   @Spec
   CommandSpec spec;



   /**
    * Reports credential source and verifies identity against the management API when configured.
    *
    * @return process exit code
    */
   @Override
   public Integer call()
   {
      String format = AuthReport.resolveFormat(output, spec);
      AuthReport report = new AuthReport();
      int exitCode = evaluate(report);
      report.print(System.out, format);
      return exitCode;
   }



   /**
    * Populates the report and determines the exit code.
    *
    * @param report report to populate
    * @return process exit code
    */
   private int evaluate(AuthReport report)
   {
      Optional<ManagementOrigin> origin;
      try
      {
         origin = ManagementOrigin.resolve(apiUrl, this::env);
      }
      catch(IllegalArgumentException e)
      {
         report.put("status", "error").put("error", "invalid management API URL: " + e.getMessage());
         return ExitCodes.USAGE;
      }

      TokenStore store = createStore();
      ResolvedCredential credential = store.resolve(origin.orElse(null));
      report.put("origin", origin.map(ManagementOrigin::origin).orElse(null));
      report.put("api-key", credential.isPresent() ? "set" : "not set");
      report.put("source", credential.sourceLabel());
      if(credential.source() == ResolvedCredential.Source.ENVIRONMENT)
      {
         report.note("QCTL_API_KEY environment override is active; stored credentials are not used");
      }
      if(credential.legacyUnboundPresent())
      {
         report.note("a legacy credential not bound to any origin is stored; it is never sent automatically. "
            + "Bind it with 'qctl auth login --api-url <url> --bind-legacy' or remove it with 'qctl auth logout'");
      }

      if(credential.error() != null)
      {
         report.put("status", "error").put("error", credential.error());
         return ExitCodes.GENERIC;
      }
      if(!credential.isPresent())
      {
         report.put("status", "unauthenticated");
         if(origin.isEmpty())
         {
            report.note("credentials are bound to a management origin; pass --api-url or set QCTL_API_URL");
         }
         return ExitCodes.AUTH;
      }
      if(offline || origin.isEmpty())
      {
         report.put("status", "unverified");
         report.note(offline
            ? "--offline: the server was not contacted"
            : "pass --api-url or set QCTL_API_URL to verify with the server");
         return ExitCodes.SUCCESS;
      }
      return verify(report, origin.get(), credential.key().orElseThrow());
   }



   /**
    * Calls the whoami endpoint on the origin and classifies the response.
    *
    * @param report report to populate
    * @param origin validated origin the credential is bound to
    * @param key    API key to send
    * @return process exit code
    */
   private int verify(AuthReport report, ManagementOrigin origin, String key)
   {
      try
      {
         @SuppressWarnings("unchecked")
         Map<String, Object> body = createApiClient(key).getJson(origin.endpoint(WHOAMI_PATH), Map.class);
         Optional<String> identity = extractIdentity(body);
         if(identity.isEmpty())
         {
            report.put("status", "verification failed");
            report.put("error", "server response is missing a non-blank identity field (one of " + IDENTITY_FIELDS + ")");
            return ExitCodes.GENERIC;
         }
         report.put("status", "verified");
         report.put("identity", identity.get());
         return ExitCodes.SUCCESS;
      }
      catch(ApiClient.ApiException e)
      {
         int status = e.httpStatus;
         if(status != ApiClient.ApiException.UNKNOWN_STATUS)
         {
            report.put("http-status", status);
         }
         if(status == HTTP_UNAUTHORIZED)
         {
            report.put("status", "invalid or expired (HTTP 401)");
            return ExitCodes.AUTH;
         }
         if(status == HTTP_FORBIDDEN)
         {
            report.put("status", "forbidden (HTTP 403 - authenticated but lacks permission)");
            return ExitCodes.AUTH;
         }
         String label = status == ApiClient.ApiException.UNKNOWN_STATUS ? "unknown HTTP status" : "HTTP " + status;
         report.put("status", "verification failed (" + label + ")");
         report.put("error", e.getMessage());
         return e.exitCode == ExitCodes.SUCCESS ? ExitCodes.GENERIC : e.exitCode;
      }
      catch(InterruptedException e)
      {
         Thread.currentThread().interrupt();
         report.put("status", "unverified (interrupted)");
         return ExitCodes.CANCELLED;
      }
      catch(Exception e)
      {
         report.put("status", "unverified (server unreachable or invalid response)");
         report.put("error", String.valueOf(e.getMessage()));
         return ExitCodes.NETWORK;
      }
   }



   /**
    * Extracts a display identity from a whoami response, requiring a non-blank string field.
    *
    * @param body parsed response body (may be {@code null})
    * @return identity (email, then sub, then user) or empty when no valid identity field is present
    */
   static Optional<String> extractIdentity(Map<String, Object> body)
   {
      if(body == null)
      {
         return Optional.empty();
      }
      for(String field : IDENTITY_FIELDS)
      {
         Object value = body.get(field);
         if(value instanceof String text)
         {
            String trimmed = text.trim();
            if(!trimmed.isEmpty() && trimmed.length() <= MAX_IDENTITY_LEN && !CredentialValidation.containsControlCharacter(trimmed))
            {
               return Optional.of(trimmed);
            }
         }
      }
      return Optional.empty();
   }



   /**
    * Looks up an environment variable. Overridable in tests.
    *
    * @param name environment variable name
    * @return environment variable value, or {@code null}
    */
   protected String env(String name)
   {
      return System.getenv(name);
   }



   /**
    * Creates an authenticated API client for identity verification. Overridable in tests.
    *
    * @param key bearer API key
    * @return configured {@link ApiClient}
    */
   protected ApiClient createApiClient(String key)
   {
      return new ApiClient(TIMEOUT, builder -> builder.header("Authorization", "Bearer " + key));
   }



   /**
    * Creates a TokenStore. Overridable in tests to inject a temporary store.
    *
    * @return token store instance rooted at the user config directory
    */
   protected TokenStore createStore()
   {
      return new TokenStore(SystemPaths.configDir());
   }
}
