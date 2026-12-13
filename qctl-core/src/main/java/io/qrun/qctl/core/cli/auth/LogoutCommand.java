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


import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import io.qrun.qctl.core.auth.DeletionOutcome;
import io.qrun.qctl.core.auth.ManagementOrigin;
import io.qrun.qctl.core.auth.TokenStore;
import io.qrun.qctl.core.http.ApiClient;
import io.qrun.qctl.core.sys.SystemPaths;
import io.qrun.qctl.shared.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;


/**
 * Revokes the stored credential for a management origin on the server and removes it locally.
 *
 * <p>Revocation and local cleanup are bound to the explicitly resolved stored credential for the
 * origin; an active {@code QCTL_API_KEY} environment override is reported but never revoked or
 * removed. Local cleanup always runs, even if remote revocation fails, and the two outcomes are
 * reported separately. Exit codes: {@code 0} success, {@link ExitCodes#PARTIAL_REMOTE_FAILURE} when
 * local cleanup succeeded but revocation failed, {@link ExitCodes#LOCAL_CLEANUP_FAILURE} when any
 * local store could not be cleaned, {@link ExitCodes#USAGE} for an invalid management URL.</p>
 *
 * @since 0.1.0
 */
@Command(name = "logout", description = "Revoke the stored credential for a management origin and remove it locally")
public class LogoutCommand implements Callable<Integer>
{
   static final String LOGOUT_PATH = "/v1/auth/logout";

   private static final Duration TIMEOUT           = Duration.ofSeconds(15L);
   private static final int      HTTP_UNAUTHORIZED = 401;

   @Option(names = "--api-url", description = "Management API base URL whose credential is revoked and removed (default: QCTL_API_URL)")
   String apiUrl;

   @Option(names = "--local-only", description = "Skip remote revocation and remove local credentials only")
   boolean localOnly;

   @Option(names = "--output", description = "Output format: text|json (default: global --output)")
   String output;

   @Spec
   CommandSpec spec;



   /**
    * Remote revocation result categories.
    */
   enum RemoteStatus
   {
      REVOKED,
      ALREADY_INVALID,
      SKIPPED,
      FAILED
   }



   /**
    * Revokes the origin-bound credential remotely (when possible) and removes local credentials.
    *
    * @return process exit code
    */
   @Override
   public Integer call()
   {
      String format = AuthReport.resolveFormat(output, spec);
      AuthReport report = new AuthReport();
      TokenStore store = createStore();

      Optional<ManagementOrigin> origin;
      try
      {
         origin = ManagementOrigin.resolve(apiUrl, this::env);
      }
      catch(IllegalArgumentException e)
      {
         report.put("status", "error").put("error", "invalid management API URL: " + e.getMessage());
         report.put("exit-code", ExitCodes.USAGE);
         report.note("nothing was revoked or removed");
         report.print(System.out, format);
         System.err.println("auth logout error: " + e.getMessage());
         return ExitCodes.USAGE;
      }

      report.put("origin", origin.map(ManagementOrigin::origin).orElse(null));
      report.put("credential-source", origin.isPresent() ? "stored:" + store.backendName() : "none");

      // 1. Remote revocation uses only the credential stored for this origin (never the env override).
      RemoteResult remote = revokeRemotely(store, origin);
      report.put("remote", remote.status().name().toLowerCase(Locale.ROOT));
      if(!remote.detail().isEmpty())
      {
         report.put("remote-detail", remote.detail());
      }

      // 2. Local cleanup always runs, independently of the remote outcome.
      List<DeletionOutcome> local = new ArrayList<>();
      origin.ifPresent(o -> local.addAll(store.clear(o)));
      local.addAll(store.clearLegacy());
      boolean localFailed = DeletionOutcome.anyFailed(local);
      boolean removedAny = local.stream().anyMatch(o -> o.status() == DeletionOutcome.Status.DELETED);
      report.put("local", localFailed ? "failed" : (removedAny ? "removed" : "nothing-to-remove"));
      report.put("local-stores", local);

      if(origin.isEmpty())
      {
         report.note("no management origin configured (--api-url or QCTL_API_URL); only legacy unbound credentials were removed");
      }
      if(store.isEnvOverrideActive())
      {
         report.put("env-override", true);
         report.note("QCTL_API_KEY is set; it was not revoked or removed and will still be used until you unset it");
      }

      int exitCode = exitCodeFor(localFailed, remote.status());
      report.put("exit-code", exitCode);
      report.print(System.out, format);
      if(localFailed)
      {
         System.err.println("auth logout: local credential cleanup FAILED; credentials may remain on this machine");
      }
      else if(remote.status() == RemoteStatus.FAILED)
      {
         System.err.println("auth logout: local credentials removed, but remote revocation FAILED; the server session may still be valid");
      }
      return exitCode;
   }



   /**
    * Maps local and remote outcomes to a process exit code (local failure takes precedence).
    *
    * @param localFailed  whether any local store failed to clean
    * @param remoteStatus remote revocation status
    * @return exit code
    */
   static int exitCodeFor(boolean localFailed, RemoteStatus remoteStatus)
   {
      if(localFailed)
      {
         return ExitCodes.LOCAL_CLEANUP_FAILURE;
      }
      if(remoteStatus == RemoteStatus.FAILED)
      {
         return ExitCodes.PARTIAL_REMOTE_FAILURE;
      }
      return ExitCodes.SUCCESS;
   }



   /**
    * Attempts remote revocation of the credential stored for the origin.
    *
    * @param store  token store
    * @param origin resolved origin, if any
    * @return remote outcome
    */
   private RemoteResult revokeRemotely(TokenStore store, Optional<ManagementOrigin> origin)
   {
      if(localOnly)
      {
         return new RemoteResult(RemoteStatus.SKIPPED, "--local-only");
      }
      if(origin.isEmpty())
      {
         return new RemoteResult(RemoteStatus.SKIPPED, "no management origin configured");
      }
      Optional<String> storedKey;
      try
      {
         storedKey = store.readStoredApiKey(origin.get());
      }
      catch(IOException | RuntimeException e)
      {
         return new RemoteResult(RemoteStatus.FAILED, "could not read stored credential: " + e.getMessage());
      }
      if(storedKey.isEmpty())
      {
         return new RemoteResult(RemoteStatus.SKIPPED, "no stored credential for " + origin.get());
      }
      try
      {
         createApiClient(storedKey.get()).postJson(origin.get().endpoint(LOGOUT_PATH), Map.of(), Void.class);
         return new RemoteResult(RemoteStatus.REVOKED, "");
      }
      catch(ApiClient.ApiException e)
      {
         if(e.httpStatus == HTTP_UNAUTHORIZED)
         {
            return new RemoteResult(RemoteStatus.ALREADY_INVALID, "server rejected the credential as invalid or expired (HTTP 401)");
         }
         String status = e.httpStatus == ApiClient.ApiException.UNKNOWN_STATUS ? "unknown status" : "HTTP " + e.httpStatus;
         return new RemoteResult(RemoteStatus.FAILED, status + ": " + e.getMessage());
      }
      catch(InterruptedException e)
      {
         Thread.currentThread().interrupt();
         return new RemoteResult(RemoteStatus.FAILED, "interrupted");
      }
      catch(Exception e)
      {
         return new RemoteResult(RemoteStatus.FAILED, String.valueOf(e.getMessage()));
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
    * Creates an authenticated API client for remote logout. Overridable in tests.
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



   /**
    * Remote revocation outcome.
    *
    * @param status outcome category
    * @param detail human-readable detail (never contains secrets)
    */
   record RemoteResult(RemoteStatus status, String detail)
   {
   }
}
