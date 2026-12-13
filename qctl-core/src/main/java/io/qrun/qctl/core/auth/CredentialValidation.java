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


import java.util.regex.Pattern;


/**
 * Input validation for values that flow into credential stores and OS credential helper commands.
 *
 * <p>Why: credential values, service names, and account identifiers are written to
 * {@code /usr/bin/security -i} (a line-oriented command interpreter), {@code secret-tool}, and
 * files. Any control character (for example CR, LF, or NUL) could terminate or inject a command,
 * so such values are rejected before persistence, migration, or command construction.</p>
 *
 * @since 0.2.1
 */
public final class CredentialValidation
{
   /** Maximum accepted length of a store identifier (service or account name). */
   static final int MAX_IDENTIFIER_LENGTH = 128;

   private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]{1," + MAX_IDENTIFIER_LENGTH + "}");



   /**
    * Non-instantiable utility class.
    */
   private CredentialValidation()
   {
   }



   /**
    * Returns whether the value contains any ISO control character (U+0000..U+001F, U+007F..U+009F).
    *
    * @param value value to inspect (may be {@code null})
    * @return {@code true} if at least one control character is present
    */
   public static boolean containsControlCharacter(String value)
   {
      if(value == null)
      {
         return false;
      }
      for(int i = 0; i < value.length(); i++)
      {
         if(Character.isISOControl(value.charAt(i)))
         {
            return true;
         }
      }
      return false;
   }



   /**
    * Rejects {@code null} values and values containing control characters.
    *
    * @param value value to validate
    * @param label human-readable label used in the error message (never the value itself)
    * @return the unchanged value
    * @throws IllegalArgumentException if the value is {@code null} or contains a control character
    */
   public static String requireNoControlCharacters(String value, String label)
   {
      if(value == null)
      {
         throw new IllegalArgumentException(label + " must not be null");
      }
      if(containsControlCharacter(value))
      {
         throw new IllegalArgumentException(label + " must not contain control characters (CR, LF, NUL, etc.)");
      }
      return value;
   }



   /**
    * Validates a credential secret value: non-blank and free of control characters.
    *
    * @param secret secret value
    * @param label  human-readable label used in the error message
    * @return the unchanged secret
    * @throws IllegalArgumentException if the secret is null, blank, or contains a control character
    */
   public static String requireValidSecret(String secret, String label)
   {
      requireNoControlCharacters(secret, label);
      if(secret.isBlank())
      {
         throw new IllegalArgumentException(label + " must not be blank");
      }
      return secret;
   }



   /**
    * Validates a credential store identifier (service or account name) against a strict safe
    * character set {@code [A-Za-z0-9._-]} with a bounded length.
    *
    * @param identifier identifier to validate
    * @param label      human-readable label used in the error message
    * @return the unchanged identifier
    * @throws IllegalArgumentException if the identifier is null or contains disallowed characters
    */
   public static String requireSafeIdentifier(String identifier, String label)
   {
      requireNoControlCharacters(identifier, label);
      if(!SAFE_IDENTIFIER.matcher(identifier).matches())
      {
         throw new IllegalArgumentException(
            label + " must match [A-Za-z0-9._-]{1," + MAX_IDENTIFIER_LENGTH + "}"
         );
      }
      return identifier;
   }
}
