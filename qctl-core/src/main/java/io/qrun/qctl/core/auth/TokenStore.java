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
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Credential store backed by OS-protected storage ({@link SecretBackend}) with
 * non-persistent {@code QCTL_API_KEY} environment override for headless/CI execution
 * and automatic one-time migration from legacy plaintext {@code tokens.json}.
 *
 * @since 0.1.0
 */
public final class TokenStore
{
   public static final String ENV_API_KEY     = "QCTL_API_KEY";
   private static final String DEFAULT_ACCOUNT = "default-api-key";
   private static final Logger LOG             = LoggerFactory.getLogger(TokenStore.class);

   private final Path                     legacyPlaintextFile;
   private final SecretBackend            backend;
   private final Function<String, String> env;



   /**
    * Creates a token store backed by OS credential storage rooted at the given config directory.
    *
    * @param configDir configuration directory (used for legacy migration and OS backend metadata)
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
      this.legacyPlaintextFile = configDir.resolve("tokens.json");
      this.backend = backend;
      this.env = env;
   }



   /**
    * Reads the active API key, checking {@code QCTL_API_KEY} first (headless/CI mode),
    * then OS-protected storage, automatically migrating and deleting any legacy plaintext {@code tokens.json}.
    *
    * @return optional API key
    */
   public Optional<String> readApiKey()
   {
      Optional<String> fromEnv = readEnvApiKey();
      if(fromEnv.isPresent())
      {
         return fromEnv;
      }
      try
      {
         Optional<String> fromBackend = backend.read(DEFAULT_ACCOUNT);
         if(fromBackend.isPresent())
         {
            deleteLegacyPlaintextQuietly();
            return fromBackend;
         }
         return migrateLegacyPlaintextIfPresent();
      }
      catch(IOException e)
      {
         LOG.warn("Unable to read API key from {}: {}", backend.backendName(), e.getMessage());
         return Optional.empty();
      }
   }



   /**
    * Describes where the active credential comes from without returning the secret value.
    *
    * @return {@code env:QCTL_API_KEY}, the OS backend name, or {@code none}
    */
   public String readCredentialSource()
   {
      if(readEnvApiKey().isPresent())
      {
         return "env:" + ENV_API_KEY;
      }
      return readApiKey().isPresent() ? backend.backendName() : "none";
   }



   /**
    * Persists the API key in OS-protected storage and deletes any legacy plaintext {@code tokens.json}.
    *
    * @param key API key
    * @throws IOException if persistence fails
    */
   public void writeApiKey(String key) throws IOException
   {
      if(key == null || key.isBlank())
      {
         throw new IllegalArgumentException("API key must not be blank");
      }
      backend.write(DEFAULT_ACCOUNT, key.trim());
      Files.deleteIfExists(legacyPlaintextFile);
   }



   /**
    * Removes stored credentials from OS-protected storage and deletes any legacy plaintext {@code tokens.json}.
    *
    * @throws IOException if deletion fails
    */
   public void clear() throws IOException
   {
      backend.delete(DEFAULT_ACCOUNT);
      Files.deleteIfExists(legacyPlaintextFile);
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
    * Reads a non-blank API key from the {@code QCTL_API_KEY} environment variable.
    *
    * @return optional API key from the environment
    */
   private Optional<String> readEnvApiKey()
   {
      String val = env.apply(ENV_API_KEY);
      if(val != null && !val.isBlank())
      {
         return Optional.of(val.trim());
      }
      return Optional.empty();
   }



   /**
    * Migrates any legacy plaintext {@code tokens.json} credential into OS-protected storage and deletes the file.
    *
    * @return optional migrated API key
    * @throws IOException if reading, storing, or deleting the legacy file fails
    */
   private Optional<String> migrateLegacyPlaintextIfPresent() throws IOException
   {
      if(!Files.exists(legacyPlaintextFile))
      {
         return Optional.empty();
      }
      String legacy = Files.readString(legacyPlaintextFile, StandardCharsets.UTF_8).trim();
      if(legacy.isEmpty())
      {
         Files.deleteIfExists(legacyPlaintextFile);
         return Optional.empty();
      }
      backend.write(DEFAULT_ACCOUNT, legacy);
      Files.deleteIfExists(legacyPlaintextFile);
      LOG.info("Migrated legacy plaintext qctl credentials into {} and removed tokens.json", backend.backendName());
      return Optional.of(legacy);
   }



   /**
    * Best-effort removal of a legacy plaintext {@code tokens.json} file.
    */
   private void deleteLegacyPlaintextQuietly()
   {
      try
      {
         Files.deleteIfExists(legacyPlaintextFile);
      }
      catch(IOException e)
      {
         LOG.warn("Unable to delete legacy plaintext tokens.json: {}", e.getMessage());
      }
   }
}
