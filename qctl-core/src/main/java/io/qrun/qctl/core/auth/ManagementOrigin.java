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


import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;


/**
 * A validated, normalized management API origin that stored credentials are bound to.
 *
 * <p>Security rules enforced by {@link #parse(String)}:</p>
 * <ul>
 *    <li>Only {@code https} is accepted, except plain {@code http} to explicit loopback
 *        development hosts ({@code localhost}, {@code 127.0.0.1}, {@code ::1}).</li>
 *    <li>Any other scheme, embedded userinfo ({@code user:pass@host}), query, fragment,
 *        missing host, invalid port, or control character is rejected.</li>
 * </ul>
 *
 * <p>The normalized origin is {@code scheme://host[:port]} lowercased with the default port
 * ({@code 443} for https, {@code 80} for http) stripped. Credentials are stored under an account
 * identifier derived deterministically from that origin (see {@link #accountId()}) so a credential
 * stored for one origin is never sent to another.</p>
 *
 * @since 0.2.1
 */
public final class ManagementOrigin
{
   /** Environment variable naming the default management API base URL. */
   public static final String ENV_API_URL = "QCTL_API_URL";

   /** Prefix of every origin-bound credential account identifier. */
   static final String ACCOUNT_PREFIX = "api-key.";

   private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
   private static final int         HTTPS_PORT     = 443;
   private static final int         HTTP_PORT      = 80;
   private static final int         MAX_PORT       = 65535;
   private static final int         NO_PORT        = -1;

   private final String scheme;
   private final String host;
   private final int    port;
   private final String basePath;
   private final String origin;



   /**
    * Creates a normalized origin (use {@link #parse(String)}).
    *
    * @param scheme   lowercase scheme
    * @param host     lowercase host (IPv6 literals in brackets)
    * @param port     explicit non-default port, or -1
    * @param basePath base path without trailing slash (may be empty)
    */
   private ManagementOrigin(String scheme, String host, int port, String basePath)
   {
      this.scheme = scheme;
      this.host = host;
      this.port = port;
      this.basePath = basePath;
      this.origin = scheme + "://" + host + (port == NO_PORT ? "" : ":" + port);
   }



   /**
    * Parses and validates a management API base URL.
    *
    * @param rawUrl user-supplied URL (for example {@code https://api.qrun.io})
    * @return validated, normalized origin
    * @throws IllegalArgumentException if the URL is malformed or violates the transport security rules
    */
   public static ManagementOrigin parse(String rawUrl)
   {
      if(rawUrl == null || rawUrl.isBlank())
      {
         throw new IllegalArgumentException("Management API URL must not be blank");
      }
      CredentialValidation.requireNoControlCharacters(rawUrl, "Management API URL");
      String trimmed = rawUrl.trim();
      URI uri;
      try
      {
         uri = new URI(trimmed);
      }
      catch(URISyntaxException e)
      {
         throw new IllegalArgumentException("Management API URL is not a valid URI: " + e.getReason(), e);
      }
      if(!uri.isAbsolute() || uri.isOpaque())
      {
         throw new IllegalArgumentException("Management API URL must be an absolute http(s) URL");
      }
      String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
      if(!"https".equals(scheme) && !"http".equals(scheme))
      {
         throw new IllegalArgumentException("Management API URL scheme must be https (got '" + scheme + "')");
      }
      if(uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@")))
      {
         throw new IllegalArgumentException("Management API URL must not contain user credentials (user:pass@host)");
      }
      if(uri.getRawQuery() != null || uri.getRawFragment() != null)
      {
         throw new IllegalArgumentException("Management API URL must not contain a query or fragment");
      }
      String host = uri.getHost();
      if(host == null || host.isEmpty())
      {
         throw new IllegalArgumentException("Management API URL must include a valid host");
      }
      host = host.toLowerCase(Locale.ROOT);
      if("::1".equals(host))
      {
         host = "[::1]";
      }
      int port = uri.getPort();
      if(port == 0 || port > MAX_PORT || port < NO_PORT)
      {
         throw new IllegalArgumentException("Management API URL port must be between 1 and " + MAX_PORT);
      }
      if(port == NO_PORT && uri.getRawAuthority() != null && uri.getRawAuthority().endsWith(":"))
      {
         throw new IllegalArgumentException("Management API URL has an empty port");
      }
      if(("https".equals(scheme) && port == HTTPS_PORT) || ("http".equals(scheme) && port == HTTP_PORT))
      {
         port = NO_PORT;
      }
      if("http".equals(scheme) && !LOOPBACK_HOSTS.contains(host))
      {
         throw new IllegalArgumentException(
            "Management API URL must use https; plain http is only allowed for localhost, 127.0.0.1, or [::1]"
         );
      }
      String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceAll("/+$", "");
      return new ManagementOrigin(scheme, host, port, path);
   }



   /**
    * Resolves the management origin from an explicit CLI value, falling back to {@code QCTL_API_URL}.
    *
    * @param cliValue explicit value (for example {@code --api-url}); may be {@code null}
    * @param env      environment lookup
    * @return validated origin, or empty if neither source is configured
    * @throws IllegalArgumentException if a configured value is invalid
    */
   public static Optional<ManagementOrigin> resolve(String cliValue, Function<String, String> env)
   {
      if(cliValue != null && !cliValue.isBlank())
      {
         return Optional.of(parse(cliValue));
      }
      String fromEnv = env.apply(ENV_API_URL);
      if(fromEnv != null && !fromEnv.isBlank())
      {
         return Optional.of(parse(fromEnv));
      }
      return Optional.empty();
   }



   /**
    * Returns the normalized origin string {@code scheme://host[:port]}.
    *
    * @return normalized origin
    */
   public String origin()
   {
      return origin;
   }



   /**
    * Returns the normalized scheme ({@code https} or {@code http}).
    *
    * @return scheme
    */
   public String scheme()
   {
      return scheme;
   }



   /**
    * Returns the normalized lowercase host (IPv6 literals in brackets).
    *
    * @return host
    */
   public String host()
   {
      return host;
   }



   /**
    * Returns the explicit non-default port, or -1 when the scheme default applies.
    *
    * @return port or -1
    */
   public int port()
   {
      return port;
   }



   /**
    * Returns whether this origin targets an explicit loopback development host.
    *
    * @return {@code true} for localhost, 127.0.0.1, or [::1]
    */
   public boolean isLoopback()
   {
      return LOOPBACK_HOSTS.contains(host);
   }



   /**
    * Builds an endpoint URI below the configured base path of this origin.
    *
    * @param path endpoint path starting with {@code /} (for example {@code /v1/auth/whoami})
    * @return absolute endpoint URI on this origin
    * @throws IllegalArgumentException if the path is not an absolute path or contains control characters
    */
   public URI endpoint(String path)
   {
      CredentialValidation.requireNoControlCharacters(path, "Endpoint path");
      if(!path.startsWith("/") || path.startsWith("//"))
      {
         throw new IllegalArgumentException("Endpoint path must start with a single '/'");
      }
      URI uri = URI.create(origin + basePath + path);
      if(!origin.equals(ManagementOrigin.parse(uri.getScheme() + "://" + uri.getRawAuthority()).origin()))
      {
         throw new IllegalArgumentException("Endpoint path escaped the management origin");
      }
      return uri;
   }



   /**
    * Returns the credential account identifier bound to this origin.
    *
    * <p>The identifier is {@code api-key.} followed by the unpadded base64url SHA-256 digest of
    * the normalized origin, so it only ever contains {@code [A-Za-z0-9._-]} and cannot inject
    * delimiters into OS credential helper commands regardless of the input URL.</p>
    *
    * @return safe, deterministic account identifier
    */
   public String accountId()
   {
      try
      {
         byte[] digest = MessageDigest.getInstance("SHA-256").digest(origin.getBytes(StandardCharsets.UTF_8));
         return ACCOUNT_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
      }
      catch(NoSuchAlgorithmException e)
      {
         throw new IllegalStateException("SHA-256 not available", e);
      }
   }



   /**
    * Origins are equal when their normalized {@code scheme://host[:port]} strings are equal.
    *
    * @param o other object
    * @return equality by normalized origin
    */
   @Override
   public boolean equals(Object o)
   {
      return o instanceof ManagementOrigin other && origin.equals(other.origin);
   }



   /**
    * Hash code of the normalized origin string.
    *
    * @return hash code
    */
   @Override
   public int hashCode()
   {
      return origin.hashCode();
   }



   /**
    * Returns the normalized origin string.
    *
    * @return normalized origin
    */
   @Override
   public String toString()
   {
      return origin;
   }
}
