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


import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import io.qrun.qctl.core.auth.DeletionOutcome;
import io.qrun.qctl.core.auth.ManagementOrigin;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.sys.SystemPaths;
import io.qrun.qctl.shared.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;


/**
 * Stores an API key bound to a management origin, or explicitly binds a legacy unbound credential.
 *
 * @since 0.1.0
 */
@Command(name = "login", description = "Store an API key for a management origin (device login flow is a stub)")
public class LoginCommand implements Callable<Integer>
{
   @Option(names = "--api-key", description = "API key to store for the management origin (mock/testing)")
   String apiKey;

   @Option(names = "--api-url", description = "Management API base URL the credential is bound to (default: QCTL_API_URL)")
   String apiUrl;

   @Option(names = "--bind-legacy", description = "Bind the legacy origin-unbound stored credential to --api-url / QCTL_API_URL")
   boolean bindLegacy;



   /**
    * Stores an origin-bound API key or binds the legacy credential.
    *
    * @return process exit code
    */
   @Override
   public Integer call()
   {
      boolean hasKey = apiKey != null && !apiKey.isBlank();
      if(!hasKey && !bindLegacy)
      {
         System.out.println("auth login: device code flow stub (V1)");
         return ExitCodes.SUCCESS;
      }
      if(hasKey && bindLegacy)
      {
         System.err.println("auth login error: --api-key and --bind-legacy are mutually exclusive");
         return ExitCodes.USAGE;
      }
      Optional<ManagementOrigin> origin;
      try
      {
         origin = ManagementOrigin.resolve(apiUrl, this::env);
      }
      catch(IllegalArgumentException e)
      {
         System.err.println("auth login error: invalid management API URL: " + e.getMessage());
         return ExitCodes.USAGE;
      }
      if(origin.isEmpty())
      {
         System.err.println("auth login error: credentials are bound to a management origin; pass --api-url or set QCTL_API_URL");
         return ExitCodes.USAGE;
      }
      try
      {
         TokenStore store = createStore();
         if(bindLegacy)
         {
            List<DeletionOutcome> cleanup = store.bindLegacyCredential(origin.get());
            System.out.println("auth login: legacy credential bound to " + origin.get() + " in " + store.backendName());
            cleanup.forEach(o -> System.out.println("  legacy cleanup " + o.describe()));
            if(DeletionOutcome.anyFailed(cleanup))
            {
               System.err.println("auth login: legacy credential copies could not all be removed");
               return ExitCodes.LOCAL_CLEANUP_FAILURE;
            }
            return ExitCodes.SUCCESS;
         }
         store.writeApiKey(origin.get(), apiKey);
         System.out.println("auth login: API key stored for " + origin.get() + " in " + store.backendName() + " (mock/testing)");
         return ExitCodes.SUCCESS;
      }
      catch(IllegalArgumentException e)
      {
         System.err.println("auth login error: " + e.getMessage());
         return ExitCodes.VALIDATION;
      }
      catch(Exception e)
      {
         System.err.println("auth login error: " + e.getMessage());
         return ExitCodes.AUTH;
      }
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
    * Creates a TokenStore. Overridable in tests to inject a temporary store.
    *
    * @return token store instance rooted at the user config directory
    */
   protected TokenStore createStore()
   {
      return new TokenStore(SystemPaths.configDir());
   }
}
