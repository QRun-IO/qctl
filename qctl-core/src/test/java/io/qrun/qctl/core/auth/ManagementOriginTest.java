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


import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/**
 * Tests for {@link ManagementOrigin} (A-9 HTTPS enforcement and origin binding).
 */
class ManagementOriginTest
{
   @ParameterizedTest
   @CsvSource({
      "https://api.qrun.io,                  https://api.qrun.io",
      "HTTPS://API.QRUN.IO/,                 https://api.qrun.io",
      "https://api.qrun.io:443/base/,        https://api.qrun.io",
      "https://api.qrun.io:8443,             https://api.qrun.io:8443",
      "http://localhost:8080,                http://localhost:8080",
      "http://LOCALHOST,                     http://localhost",
      "http://127.0.0.1:80,                  http://127.0.0.1",
      "http://[::1]:9000,                    http://[::1]:9000",
      "'  https://api.qrun.io  ',            https://api.qrun.io"
   })
   void accepted_urls_normalize_to_scheme_host_port(String raw, String expected)
   {
      assertThat(ManagementOrigin.parse(raw).origin()).isEqualTo(expected);
   }



   @ParameterizedTest
   @ValueSource(strings = {
      "http://api.qrun.io",
      "http://10.0.0.5",
      "http://127.0.0.2",
      "http://localhost.evil.com",
      "http://127.0.0.1.nip.io",
      "ftp://api.qrun.io",
      "file:///etc/passwd",
      "javascript:alert(1)",
      "ws://localhost",
      "api.qrun.io",
      "/relative/path",
      "https://user:pass@api.qrun.io",
      "https://user@api.qrun.io",
      "http://localhost@evil.com",
      "https://api.qrun.io?x=1",
      "https://api.qrun.io#frag",
      "https://api.qrun.io:0",
      "https://api.qrun.io:99999",
      "https://",
      "https://api.qrun.io\n",
      "https://api.qrun.io/\r\nX-Evil: 1",
      "   "
   })
   void insecure_or_malformed_urls_are_rejected(String raw)
   {
      assertThatThrownBy(() -> ManagementOrigin.parse(raw)).isInstanceOf(IllegalArgumentException.class);
   }



   @Test
   void plain_http_error_message_explains_loopback_exception()
   {
      assertThatThrownBy(() -> ManagementOrigin.parse("http://api.qrun.io"))
         .hasMessageContaining("https")
         .hasMessageContaining("localhost");
   }



   @Test
   void account_id_is_safe_deterministic_and_distinct_per_origin()
   {
      ManagementOrigin a = ManagementOrigin.parse("https://a.qrun.io");
      ManagementOrigin aAgain = ManagementOrigin.parse("HTTPS://A.QRUN.IO:443/other/path");
      ManagementOrigin b = ManagementOrigin.parse("https://b.qrun.io");
      ManagementOrigin aPort = ManagementOrigin.parse("https://a.qrun.io:8443");

      assertThat(a.accountId()).startsWith(ManagementOrigin.ACCOUNT_PREFIX);
      assertThat(CredentialValidation.requireSafeIdentifier(a.accountId(), "account")).isEqualTo(a.accountId());
      assertThat(a.accountId()).isEqualTo(aAgain.accountId());
      assertThat(a).isEqualTo(aAgain).hasSameHashCodeAs(aAgain);
      assertThat(a.accountId()).isNotEqualTo(b.accountId()).isNotEqualTo(aPort.accountId());
      assertThat(a.accountId()).isNotEqualTo(SecretBackend.LEGACY_ACCOUNT);
   }



   @Test
   void endpoint_stays_on_origin_and_keeps_base_path()
   {
      ManagementOrigin origin = ManagementOrigin.parse("https://api.qrun.io/base/");
      assertThat(origin.endpoint("/v1/auth/whoami").toString()).isEqualTo("https://api.qrun.io/base/v1/auth/whoami");
      assertThat(ManagementOrigin.parse("https://api.qrun.io").endpoint("/v1/x").toString()).isEqualTo("https://api.qrun.io/v1/x");
      assertThatThrownBy(() -> origin.endpoint("//evil.com/x")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> origin.endpoint("v1/x")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> origin.endpoint("/v1\n/x")).isInstanceOf(IllegalArgumentException.class);
   }



   @Test
   void resolve_prefers_cli_value_then_env_then_empty()
   {
      Map<String, String> env = Map.of(ManagementOrigin.ENV_API_URL, "https://env.qrun.io");
      assertThat(ManagementOrigin.resolve("https://cli.qrun.io", env::get)).map(ManagementOrigin::origin).contains("https://cli.qrun.io");
      assertThat(ManagementOrigin.resolve(null, env::get)).map(ManagementOrigin::origin).contains("https://env.qrun.io");
      assertThat(ManagementOrigin.resolve(" ", k -> null)).isEmpty();
      assertThatThrownBy(() -> ManagementOrigin.resolve(null, k -> "http://evil.example"))
         .isInstanceOf(IllegalArgumentException.class);
   }



   @Test
   void loopback_detection_and_accessors()
   {
      ManagementOrigin local = ManagementOrigin.parse("http://localhost:4010");
      assertThat(local.isLoopback()).isTrue();
      assertThat(local.scheme()).isEqualTo("http");
      assertThat(local.host()).isEqualTo("localhost");
      assertThat(local.port()).isEqualTo(4010);
      assertThat(local.toString()).isEqualTo("http://localhost:4010");
      assertThat(ManagementOrigin.parse("https://api.qrun.io").isLoopback()).isFalse();
      assertThat(ManagementOrigin.parse("https://api.qrun.io").port()).isEqualTo(-1);
   }
}
