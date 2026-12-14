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


import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/**
 * Tests for {@link CredentialValidation} (A-10 control character and identifier hardening).
 */
class CredentialValidationTest
{
   @Test
   void every_c0_control_character_and_del_is_rejected_in_secrets()
   {
      for(char c = 0; c <= 0x1F; c++)
      {
         String value = "abc" + c + "def";
         assertThat(CredentialValidation.containsControlCharacter(value)).as("char %d", (int) c).isTrue();
         assertThatThrownBy(() -> CredentialValidation.requireValidSecret(value, "API key"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters")
            .hasMessageNotContaining("abc");
      }
      assertThatThrownBy(() -> CredentialValidation.requireValidSecret("abc\u007Fdef", "API key"))
         .isInstanceOf(IllegalArgumentException.class);
   }



   @Test
   void command_injection_payloads_are_rejected()
   {
      List<String> payloads = List.of(
         "key\ndelete-keychain login.keychain",
         "key\r\nadd-generic-password -s evil",
         "key\u0000tail"
      );
      for(String payload : payloads)
      {
         assertThatThrownBy(() -> CredentialValidation.requireValidSecret(payload, "API key"))
            .isInstanceOf(IllegalArgumentException.class);
      }
   }



   @Test
   void valid_secrets_pass_unchanged_including_quotes_and_spaces()
   {
      assertThat(CredentialValidation.requireValidSecret("qk_live_ABC-123", "k")).isEqualTo("qk_live_ABC-123");
      assertThat(CredentialValidation.requireValidSecret("a \"quoted\" \\ value", "k")).isEqualTo("a \"quoted\" \\ value");
   }



   @Test
   void null_and_blank_secrets_are_rejected()
   {
      assertThatThrownBy(() -> CredentialValidation.requireValidSecret(null, "k")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> CredentialValidation.requireValidSecret("   ", "k")).isInstanceOf(IllegalArgumentException.class);
      assertThat(CredentialValidation.containsControlCharacter(null)).isFalse();
   }



   @ParameterizedTest
   @ValueSource(strings = {"default-api-key", "api-key.AbC_09-x", "io.qrun.qctl"})
   void safe_identifiers_are_accepted(String identifier)
   {
      assertThat(CredentialValidation.requireSafeIdentifier(identifier, "account")).isEqualTo(identifier);
   }



   @ParameterizedTest
   @ValueSource(strings = {"", "a b", "a\"b", "a\\b", "a;b", "-a $(x)", "a/b", "a\nb", "été"})
   void unsafe_identifiers_are_rejected(String identifier)
   {
      assertThatThrownBy(() -> CredentialValidation.requireSafeIdentifier(identifier, "account"))
         .isInstanceOf(IllegalArgumentException.class);
   }



   @Test
   void identifiers_longer_than_the_limit_are_rejected()
   {
      String max = "a".repeat(CredentialValidation.MAX_IDENTIFIER_LENGTH);
      assertThat(CredentialValidation.requireSafeIdentifier(max, "account")).isEqualTo(max);
      assertThatThrownBy(() -> CredentialValidation.requireSafeIdentifier(max + "a", "account"))
         .isInstanceOf(IllegalArgumentException.class);
   }
}
