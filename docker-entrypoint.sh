#!/bin/sh
# Container entrypoint.
#  1. Makes the Aiven Kafka client certificates (mTLS) available to the JVM, from either
#     - Render Secret Files: /etc/secrets/ca.pem, /etc/secrets/service.cert, /etc/secrets/service.key
#     - or env vars AIVEN_KAFKA_CA_PEM / AIVEN_KAFKA_CERT_PEM / AIVEN_KAFKA_KEY_PEM
#       (literal PEM, PEM with escaped "\n", or base64-encoded PEM).
#     The resulting paths are exported as AIVEN_KAFKA_CA_LOCATION / _CERT_LOCATION / _KEY_LOCATION,
#     which application-prod.yml reads (as file: URLs) for the Spring SSL bundle "aiven-kafka".
#  2. Accepts an Aiven-style postgres:// / postgresql:// service URI in POSTGRES_URL and converts it
#     to a jdbc:postgresql:// URL.
#  3. Drops root privileges and starts the JVM with the 512 MB-safe JAVA_OPTS.
set -e

CERT_DIR=/tmp/kafka-certs
mkdir -p "$CERT_DIR"

# prepare_cert <secret file name> <env var name> <location env var name>
prepare_cert() {
  file_name="$1"; env_name="$2"; loc_name="$3"
  eval "current_loc=\${$loc_name:-}"
  eval "env_value=\${$env_name:-}"
  secret_path="/etc/secrets/$file_name"
  target="$CERT_DIR/$file_name"

  if [ -n "$current_loc" ]; then
    return 0   # explicit override wins
  fi

  if [ -n "$env_value" ]; then
    case "$env_value" in
      *"BEGIN "*)
        # literal PEM; turn escaped newlines into real ones
        printf '%b\n' "$env_value" > "$target" ;;
      *)
        printf '%s' "$env_value" | tr -d '\r\n ' | base64 -d > "$target"           || { echo "ERROR: $env_name is neither PEM nor valid base64" >&2; exit 1; }
        printf '\n' >> "$target" ;;
    esac
  elif [ -f "$secret_path" ]; then
    if [ -r "$secret_path" ]; then
      cp "$secret_path" "$target"
    else
      echo "ERROR: $secret_path exists but is not readable" >&2; exit 1
    fi
  else
    echo "WARN: Kafka certificate $file_name not found (no $env_name env var, no $secret_path)." >&2
    echo "      Kafka TLS will fail unless AIVEN_KAFKA_*_LOCATION points at existing files." >&2
    return 0
  fi

  chmod 600 "$target" 2>/dev/null || true
  chown appuser:app "$target" 2>/dev/null || true
  export "$loc_name=file:$target"
}

if [ "${SPRING_PROFILES_ACTIVE:-}" = "prod" ] || echo ",${SPRING_PROFILES_ACTIVE:-}," | grep -q ",prod,"; then
  prepare_cert ca.pem       AIVEN_KAFKA_CA_PEM   AIVEN_KAFKA_CA_LOCATION
  prepare_cert service.cert AIVEN_KAFKA_CERT_PEM AIVEN_KAFKA_CERT_LOCATION
  prepare_cert service.key  AIVEN_KAFKA_KEY_PEM  AIVEN_KAFKA_KEY_LOCATION
fi

# Aiven shows "postgres://user:pass@host:port/db?sslmode=require"; Spring needs a JDBC URL.
if [ -n "${POSTGRES_URL:-}" ]; then
  case "$POSTGRES_URL" in
    postgres://*|postgresql://*)
      rest="${POSTGRES_URL#*://}"
      case "$rest" in
        *@*)
          userinfo="${rest%@*}"
          hostpart="${rest##*@}"
          if [ -z "${POSTGRES_USER:-}" ]; then export POSTGRES_USER="${userinfo%%:*}"; fi
          if [ -z "${POSTGRES_PASSWORD:-}" ] && [ "$userinfo" != "${userinfo#*:}" ]; then
            export POSTGRES_PASSWORD="${userinfo#*:}"
          fi
          rest="$hostpart" ;;
      esac
      export POSTGRES_URL="jdbc:postgresql://$rest"
      echo "Converted POSTGRES_URL service URI to a JDBC URL."
      ;;
  esac
fi

chown appuser:app "$CERT_DIR" 2>/dev/null || true

if [ "$(id -u)" = "0" ]; then
  exec su-exec appuser:app java $JAVA_OPTS -jar /app/app.jar "$@"
else
  exec java $JAVA_OPTS -jar /app/app.jar "$@"
fi
