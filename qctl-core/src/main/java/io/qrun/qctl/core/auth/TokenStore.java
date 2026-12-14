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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Origin-bound credential store backed by OS-protected storage ({@link SecretBackend}), with a
 * non-persistent {@code QCTL_API_KEY} environment override for headless/CI execution.
 *
 * <p>Every stored credential is bound to a normalized {@link ManagementOrigin}: it is stored under
 * {@link ManagementOrigin#accountId()} and is only ever returned for that same origin, so a key
 * issued for origin A is never sent to origin B.</p>
 *
 * <p>Legacy credentials (the pre-0.2.1 single {@value SecretBackend#LEGACY_ACCOUNT} account and the
 * plaintext {@code tokens.json}) are not bound to any origin. The plaintext file is migrated into
 * protected storage (still unbound) and deleted, but a legacy credential is <em>never</em> returned for
 * use with any origin; the user must explicitly bind it with {@link #bindLegacyCredential(ManagementOrigin)}.</p>
 *
 * @since 0.1.0
 */
public final class TokenStore
{
   /** Environment variable holding a per-invocation API key override. */
   public static final String ENV_API_KEY = "QCTL_API_KEY";

   /** Source label reported when the environment override is in use. */
   public static final String ENV_SOURCE_LABEL = "env:" + ENV_API_KEY;

   /** Store name reported for the legacy plaintext tokens.json file. */
   public static final String LEGACY_PLAINTEXT_STORE = "legacy-plaintext-tokens-json";

   private static final String LEGACY_PLAINTEXT_FILE = "tokens.json";
   private static final Logger LOG                   = LoggerFactory.getLogger(TokenStore.class);

   private final Path                     legacyPlaintextFile;
   private final SecretBackend            backend;
   private final Function<String, String> env;



   /**
    * Creates a token store backed by OS credential storage rooted at the given config directory.
    *
    * @param configDir configuration directory (used for legacy migration and OS backend files)
    */
   public TokenStore(Path configDir)
   {
      this(configDir, new OsCredentialBackend(configDir), System::getenv);
   }



   /**
    * Creates a token store with an explicit backend and environment lookup (for testing and custom hosts).
    *
    * @param configDir configuration directory
    * @param backend   protected secret storage backend
    * @param env       environment variable lookup function
    */
   public TokenStore(Path configDir, SecretBackend backend, Function<String, String> env)
   {
      this.legacyPlaintextFile = configDir.resolve(LEGACY_PLAINTEXT_FILE);
      this.backend = backend;
      this.env = env;
   }



   /**
    * Returns whether a non-blank {@code QCTL_API_KEY} environment override is set (valid or not).
    *
    * @return {@code true} if the environment override is active
    */
   public boolean isEnvOverrideActive()
   {
      String val = env.apply(ENV_API_KEY);
      return val != null && !val.isBlank();
   }



   /**
    * Reads a validated API key from the {@code QCTL_API_KEY} environment variable.
    *
    * @return optional API key from the environment
    * @throws IllegalArgumentException if the variable contains control characters
    */
   public Optional<String> readEnvApiKey()
   {
      if(!isEnvOverrideActive())
      {
         return Optional.empty();
      }
      String value = env.apply(ENV_API_KEY).trim();
      return Optional.of(CredentialValidation.requireValidSecret(value, ENV_API_KEY));
   }



   /**
    * Resolves the credential to send to the given origin: the {@code QCTL_API_KEY} override first,
    * then the credential stored for exactly that origin. Legacy unbound credentials are reported but never returned.
    *
    * @param origin target management origin, or {@code null} when none is configured (only the env override applies)
    * @return resolved credential (never {@code null})
    */
   public ResolvedCredential resolve(ManagementOrigin origin)
   {
      boolean legacy = legacyCredentialPresentQuietly();
      try
      {
         Optional<String> fromEnv = readEnvApiKey();
         if(fromEnv.isPresent())
         {
            return ResolvedCredential.environment(fromEnv.get(), legacy);
         }
      }
      catch(IllegalArgumentException e)
      {
         return ResolvedCredential.none(legacy, e.getMessage());
      }
      if(origin == null)
      {
         return ResolvedCredential.none(legacy, null);
      }
      try
      {
         Optional<String> stored = readStoredApiKey(origin);
         if(stored.isPresent())
         {
            return ResolvedCredential.stored(stored.get(), backend.backendName());
         }
         return ResolvedCredential.none(legacy, null);
      }
      catch(IOException | RuntimeException e)
      {
         return ResolvedCredential.none(legacy, "Unable to read credential from " + backend.backendName() + ": " + e.getMessage());
      }
   }



   /**
    * Convenience lookup of the API key to send to the given origin (see {@link #resolve(ManagementOrigin)}).
    *
    * @param origin target management origin (must not be {@code null})
    * @return optional API key; empty when none is available or the store cannot be read
    */
   public Optional<String> readApiKey(ManagementOrigin origin)
   {
      Objects.requireNonNull(origin, "origin");
      ResolvedCredential credential = resolve(origin);
      if(credential.error() != null)
      {
         LOG.warn("{}", credential.error());
      }
      return credential.key();
   }



   /**
    * Reads the credential stored for exactly this origin, ignoring the environment override.
    *
    * @param origin management origin (must not be {@code null})
    * @return optional stored API key
    * @throws IOException if the store cannot be read or holds a malformed value
    */
   public Optional<String> readStoredApiKey(ManagementOrigin origin) throws IOException
   {
      Objects.requireNonNull(origin, "origin");
      return readValidated(origin.accountId());
   }



   /**
    * Persists the API key in OS-protected storage bound to the given origin.
    *
    * @param origin management origin the key is issued for
    * @param key    API key
    * @throws IOException              if persistence fails
    * @throws IllegalArgumentException if the key is blank or contains control characters
    */
   public void writeApiKey(ManagementOrigin origin, String key) throws IOException
   {
      Objects.requireNonNull(origin, "origin");
      if(key == null || key.isBlank())
      {
         throw new IllegalArgumentException("API key must not be blank");
      }
      String value = CredentialValidation.requireValidSecret(key.trim(), "API key");
      backend.write(origin.accountId(), value);
   }



   /**
    * Returns whether a legacy, origin-unbound credential exists, migrating any plaintext {@code tokens.json}
    * into protected storage (still unbound) and deleting it.
    *
    * @return {@code true} if a legacy credential is present
    * @throws IOException if the store cannot be read or the plaintext file cannot be migrated
    */
   public boolean hasLegacyCredential() throws IOException
   {
      migrateLegacyPlaintextIfPresent();
      return readValidated(SecretBackend.LEGACY_ACCOUNT).isPresent() || Files.exists(legacyPlaintextFile, LinkOption.NOFOLLOW_LINKS);
   }



   /**
    * Explicitly binds the legacy unbound credential to the given origin and removes the legacy copies.
    *
    * @param origin origin the user confirmed the legacy key belongs to
    * @return outcomes of removing the legacy copies
    * @throws IOException if no legacy credential exists or it cannot be re-stored and verified
    */
   public List<DeletionOutcome> bindLegacyCredential(ManagementOrigin origin) throws IOException
   {
      Objects.requireNonNull(origin, "origin");
      migrateLegacyPlaintextIfPresent();
      String legacy = readValidated(SecretBackend.LEGACY_ACCOUNT)
         .orElseThrow(() -> new IOException("No legacy credential is stored"));
      backend.write(origin.accountId(), legacy);
      Optional<String> bound = readValidated(origin.accountId());
      if(bound.isEmpty() || !bound.get().equals(legacy))
      {
         throw new IOException("Legacy credential could not be verified after binding to " + origin);
      }
      return clearLegacy();
   }



   /**
    * Removes the credential bound to the given origin from every applicable store.
    *
    * @param origin management origin
    * @return one outcome per store attempted
    */
   public List<DeletionOutcome> clear(ManagementOrigin origin)
   {
      Objects.requireNonNull(origin, "origin");
      return backend.delete(origin.accountId());
   }



   /**
    * Removes the legacy unbound credential from protected storage and deletes any plaintext {@code tokens.json}.
    *
    * @return one outcome per store attempted (backend stores plus the plaintext file)
    */
   public List<DeletionOutcome> clearLegacy()
   {
      List<DeletionOutcome> outcomes = new ArrayList<>(backend.delete(SecretBackend.LEGACY_ACCOUNT));
      try
      {
         boolean deleted = SecureFiles.deleteVerified(legacyPlaintextFile);
         outcomes.add(deleted ? DeletionOutcome.deleted(LEGACY_PLAINTEXT_STORE) : DeletionOutcome.absent(LEGACY_PLAINTEXT_STORE));
      }
      catch(IOException | RuntimeException e)
      {
         outcomes.add(DeletionOutcome.failed(LEGACY_PLAINTEXT_STORE, e.getMessage()));
      }
      return List.copyOf(outcomes);
   }



   /**
    * Returns the underlying credential backend name.
    *
    * @return backend name
    */
   public String backendName()
   {
      return backend.backendName();
   }



   /**
    * Reads and validates a stored value for an account.
    *
    * @param account account identifier
    * @return optional validated secret
    * @throws IOException if reading fails or the stored value contains control characters
    */
   private Optional<String> readValidated(String account) throws IOException
   {
      Optional<String> value = backend.read(account);
      if(value.isEmpty())
      {
         return value;
      }
      if(CredentialValidation.containsControlCharacter(value.get()) || value.get().isBlank())
      {
         throw new IOException("Stored credential is malformed (blank or contains control characters)");
      }
      return value;
   }



   /**
    * Returns whether a legacy credential is present, logging (not throwing) on failure.
    *
    * @return {@code true} if present or if presence could not be determined because the plaintext file remains
    */
   private boolean legacyCredentialPresentQuietly()
   {
      try
      {
         return hasLegacyCredential();
      }
      catch(IOException | RuntimeException e)
      {
         LOG.warn("Unable to inspect legacy qctl credentials: {}", e.getMessage());
         return Files.exists(legacyPlaintextFile, LinkOption.NOFOLLOW_LINKS);
      }
   }



   /**
    * Migrates a legacy plaintext {@code tokens.json} credential into protected storage under the
    * unbound legacy account and deletes the file. Values containing control characters are rejected
    * before anything is persisted and the file is left in place for explicit cleanup via logout.
    *
    * @throws IOException if reading, validating, storing, or deleting the legacy file fails
    */
   private void migrateLegacyPlaintextIfPresent() throws IOException
   {
      if(Files.isSymbolicLink(legacyPlaintextFile))
      {
         throw new IOException("Legacy tokens.json must not be a symbolic link");
      }
      if(!Files.isRegularFile(legacyPlaintextFile, LinkOption.NOFOLLOW_LINKS))
      {
         return;
      }
      String legacy = Files.readString(legacyPlaintextFile, StandardCharsets.UTF_8).trim();
      if(legacy.isEmpty())
      {
         SecureFiles.deleteVerified(legacyPlaintextFile);
         return;
      }
      if(CredentialValidation.containsControlCharacter(legacy))
      {
         throw new IOException("Legacy tokens.json contains control characters and was not migrated; run 'qctl auth logout' to remove it");
      }
      backend.write(SecretBackend.LEGACY_ACCOUNT, legacy);
      SecureFiles.deleteVerified(legacyPlaintextFile);
      LOG.info("Migrated legacy plaintext qctl credential into {} (unbound) and removed tokens.json", backend.backendName());
   }
}
