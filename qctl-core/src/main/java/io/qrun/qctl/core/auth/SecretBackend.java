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
import java.util.Optional;


/**
 * Platform-protected credential persistence backend for qctl.
 *
 * @since 0.2.0
 */
public interface SecretBackend
{
   /**
    * Reads a stored secret for the given account key.
    *
    * @param account logical credential account identifier
    * @return optional secret value
    * @throws IOException if the underlying credential store cannot be accessed
    */
   Optional<String> read(String account) throws IOException;



   /**
    * Persists a secret for the given account key.
    *
    * @param account logical credential account identifier
    * @param secret  secret value to protect
    * @throws IOException if the underlying credential store cannot be written
    */
   void write(String account, String secret) throws IOException;



   /**
    * Removes any stored secret for the given account key.
    *
    * @param account logical credential account identifier
    * @throws IOException if the underlying credential store cannot be updated
    */
   void delete(String account) throws IOException;



   /**
    * Human-readable name of this backend (for example, windows-dpapi or macos-keychain).
    *
    * @return backend identifier
    */
   String backendName();
}
