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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;


/**
 * In-memory {@link SecretBackend} for tests, enforcing the same validation contract as the OS backend
 * and supporting injected delete/read failures.
 */
public final class InMemorySecretBackend implements SecretBackend
{
   public static final String NAME = "in-memory-test";

   public final Map<String, String> data           = new LinkedHashMap<>();
   public final Set<String>         failDeleteFor  = new HashSet<>();
   public final Set<String>         failReadFor    = new HashSet<>();



   @Override
   public Optional<String> read(String account) throws IOException
   {
      CredentialValidation.requireSafeIdentifier(account, "Credential account");
      if(failReadFor.contains(account))
      {
         throw new IOException("simulated read failure");
      }
      return Optional.ofNullable(data.get(account));
   }



   @Override
   public void write(String account, String secret)
   {
      CredentialValidation.requireSafeIdentifier(account, "Credential account");
      CredentialValidation.requireValidSecret(secret, "Credential value");
      data.put(account, secret);
   }



   @Override
   public List<DeletionOutcome> delete(String account)
   {
      if(failDeleteFor.contains(account))
      {
         return List.of(DeletionOutcome.failed(NAME, "simulated delete failure"));
      }
      return List.of(data.remove(account) != null ? DeletionOutcome.deleted(NAME) : DeletionOutcome.absent(NAME));
   }



   @Override
   public String backendName()
   {
      return NAME;
   }
}
