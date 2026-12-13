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
import io.qrun.qctl.shared.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;


@Command(name = "logout", description = "Revoke remote session (when configured) and remove stored credentials")
public class LogoutCommand implements Runnable
{
   private static final Duration TIMEOUT = Duration.ofSeconds(15L);

   @Option(names = "--api-url", description = "Management API base URL for remote token revocation (default: QCTL_API_URL)")
   String apiUrl;

   @Option(names = "--local-only", description = "Skip remote revocation and remove local credentials only")
   boolean localOnly;



   @Override
   public void run()
   {
      try
      {
         TokenStore store = createStore();
         Optional<String> existingKey = store.readApiKey();
         String resolvedUrl = resolveApiUrl();
         String remoteNote = "skipped (local-only)";
         boolean remoteFailed = false;

         if(existingKey.isPresent() && !localOnly && resolvedUrl != null)
         {
            try
            {
               URI logoutUri = URI.create(resolvedUrl.replaceAll("/+$", "") + "/v1/auth/logout");
               createApiClient(existingKey.get()).postJson(logoutUri, Map.of(), Void.class);
               remoteNote = "revoked on server";
            }
            catch(Exception remoteError)
            {
               remoteFailed = true;
               remoteNote = "warning: remote revocation failed (" + remoteError.getMessage() + ")";
            }
         }
         else if(existingKey.isPresent() && !localOnly)
         {
            remoteNote = "local removal only (no --api-url or QCTL_API_URL configured)";
         }

         store.clear();
         if(remoteFailed)
         {
            System.out.println("auth logout: removed stored token locally; " + remoteNote);
         }
         else
         {
            System.out.println("auth logout: removed stored token (" + remoteNote + ")");
         }
      }
      catch(Exception e)
      {
         System.err.println("auth logout error: " + e.getMessage());
         System.exit(ExitCodes.AUTH);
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
    * Creates an authenticated API client for remote logout. Overridable in tests.
    *
    * @param key bearer API key
    * @return configured {@link ApiClient}
    */
   protected ApiClient createApiClient(String key)
   {
      return new ApiClient(TIMEOUT, builder -> builder.header("Authorization", "Bearer " + key));
   }



   /***************************************************************************
    * Creates a TokenStore. Overridable in tests to inject a temporary store.
    *
    * @return token store instance rooted at the user config directory
    ***************************************************************************/
   protected TokenStore createStore()
   {
      return new TokenStore(SystemPaths.configDir());
   }
}
