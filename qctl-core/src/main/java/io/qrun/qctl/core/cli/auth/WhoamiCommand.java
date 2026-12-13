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


import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.http.ApiClient;
import io.qrun.qctl.core.sys.SystemPaths;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;


@Command(name = "whoami", description = "Show current credential status and verify identity against the management API")
public class WhoamiCommand implements Runnable
{
   private static final Duration TIMEOUT           = Duration.ofSeconds(15L);
   private static final int      HTTP_UNAUTHORIZED = 401;
   private static final int      HTTP_FORBIDDEN    = 403;

   @Option(names = "--api-url", description = "Management API base URL to verify identity (default: QCTL_API_URL)")
   String apiUrl;

   @Option(names = "--offline", description = "Check local credential presence only without contacting the server")
   boolean offline;



   /***************************************************************************
    * Reports credential source and verifies identity against the management API when configured.
    *
    * @since 0.1.0
    ***************************************************************************/
   @Override
   public void run()
   {
      TokenStore store = createStore();
      Optional<String> apiKey = store.readApiKey();
      String source = store.readCredentialSource();
      if(apiKey.isEmpty())
      {
         System.out.println("api-key: not set");
         System.out.println("source: none");
         System.out.println("status: unauthenticated");
         return;
      }

      System.out.println("api-key: set");
      System.out.println("source: " + source);

      String resolvedUrl = resolveApiUrl();
      if(offline || resolvedUrl == null)
      {
         System.out.println("status: unverified (local credential present; pass --api-url or set QCTL_API_URL to verify with server)");
         return;
      }

      try
      {
         URI whoamiUri = URI.create(resolvedUrl.replaceAll("/+$", "") + "/v1/auth/whoami");
         @SuppressWarnings("unchecked")
         Map<String, Object> identity = createApiClient(apiKey.get()).getJson(whoamiUri, Map.class);
         Object subject = identity.getOrDefault("email", identity.getOrDefault("sub", identity.getOrDefault("user", "unknown")));
         System.out.println("status: verified");
         System.out.println("identity: " + subject);
      }
      catch(ApiClient.ApiException e)
      {
         int status = e.problem != null && e.problem.status != null ? e.problem.status : 0;
         if(status == HTTP_FORBIDDEN)
         {
            System.out.println("status: forbidden (HTTP 403 - authenticated but lacks permission)");
         }
         else if(status == HTTP_UNAUTHORIZED)
         {
            System.out.println("status: invalid or expired (HTTP 401)");
         }
         else
         {
            System.out.println("status: verification failed (" + e.getMessage() + ")");
         }
      }
      catch(Exception e)
      {
         System.out.println("status: unverified (server unreachable: " + e.getMessage() + ")");
      }
   }



   /**
    * Resolves the management API base URL from {@code --api-url} or {@code QCTL_API_URL}.
    *
    * @return trimmed API base URL, or {@code null} if not configured
    */
   private String resolveApiUrl()
   {
      if(apiUrl != null && !apiUrl.isBlank())
      {
         return apiUrl.trim();
      }
      String fromEnv = env("QCTL_API_URL");
      return (fromEnv != null && !fromEnv.isBlank()) ? fromEnv.trim() : null;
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
