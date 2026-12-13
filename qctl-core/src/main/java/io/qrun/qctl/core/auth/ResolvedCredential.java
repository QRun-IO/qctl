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


import java.util.Objects;
import java.util.Optional;


/**
 * The credential qctl would send to a specific management origin, together with where it came from.
 *
 * <p>{@link #toString()} never includes the secret value.</p>
 *
 * @param source               where the credential was resolved from
 * @param apiKey               the API key, or {@code null} when none is available
 * @param sourceLabel          human-readable source ({@code env:QCTL_API_KEY}, the backend name, or {@code none})
 * @param legacyUnboundPresent whether a legacy, origin-unbound credential exists (never sent automatically)
 * @param error                description of a credential store read failure, or {@code null}
 * @since 0.2.1
 */
public record ResolvedCredential(Source source, String apiKey, String sourceLabel, boolean legacyUnboundPresent, String error)
{
   /** Label used when no credential is available. */
   public static final String NONE_LABEL = "none";



   /**
    * Credential origin categories.
    */
   public enum Source
   {
      /** Supplied by the QCTL_API_KEY environment variable for this invocation only. */
      ENVIRONMENT,
      /** Read from protected storage under the account bound to the requested origin. */
      STORED,
      /** No usable credential for the requested origin. */
      NONE
   }



   /**
    * Canonical constructor validating required fields.
    *
    * @param source               credential source
    * @param apiKey               API key or {@code null}
    * @param sourceLabel          human-readable source label
    * @param legacyUnboundPresent whether a legacy unbound credential exists
    * @param error                read failure description or {@code null}
    */
   public ResolvedCredential
   {
      Objects.requireNonNull(source, "source");
      Objects.requireNonNull(sourceLabel, "sourceLabel");
      if(source != Source.NONE && (apiKey == null || apiKey.isBlank()))
      {
         throw new IllegalArgumentException("A resolved credential must carry a non-blank API key");
      }
   }



   /**
    * Creates a credential resolved from the {@code QCTL_API_KEY} environment variable.
    *
    * @param apiKey               API key
    * @param legacyUnboundPresent whether a legacy unbound credential also exists
    * @return resolved credential
    */
   public static ResolvedCredential environment(String apiKey, boolean legacyUnboundPresent)
   {
      return new ResolvedCredential(Source.ENVIRONMENT, apiKey, TokenStore.ENV_SOURCE_LABEL, legacyUnboundPresent, null);
   }



   /**
    * Creates a credential read from origin-bound protected storage.
    *
    * @param apiKey      API key
    * @param backendName backend that holds the credential
    * @return resolved credential
    */
   public static ResolvedCredential stored(String apiKey, String backendName)
   {
      return new ResolvedCredential(Source.STORED, apiKey, backendName, false, null);
   }



   /**
    * Creates an empty resolution.
    *
    * @param legacyUnboundPresent whether a legacy unbound credential exists
    * @param error                read failure description or {@code null}
    * @return resolved credential without a key
    */
   public static ResolvedCredential none(boolean legacyUnboundPresent, String error)
   {
      return new ResolvedCredential(Source.NONE, null, NONE_LABEL, legacyUnboundPresent, error);
   }



   /**
    * Returns the API key if one was resolved.
    *
    * @return optional API key
    */
   public Optional<String> key()
   {
      return Optional.ofNullable(apiKey);
   }



   /**
    * Returns whether an API key was resolved.
    *
    * @return {@code true} when a key is available
    */
   public boolean isPresent()
   {
      return apiKey != null;
   }



   /**
    * Returns a description without the secret value.
    *
    * @return redacted description
    */
   @Override
   public String toString()
   {
      return "ResolvedCredential[source=" + source + ", sourceLabel=" + sourceLabel
         + ", apiKey=" + (apiKey == null ? "absent" : "[REDACTED]")
         + ", legacyUnboundPresent=" + legacyUnboundPresent
         + ", error=" + error + "]";
   }
}
