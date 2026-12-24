#!/bin/bash

# ===========================================
# Pudel Discord Bot - Docker Entrypoint
# Handles permissions fix and application startup
#
# UPDATE WORKFLOW (from the host):
#   git pull origin main
#   docker compose build pudel
#   docker compose up -d pudel
# ===========================================

set -e

echo "========================================="
echo "   Pudel Discord Bot - Starting...      "
echo "========================================="

# ===========================================
# [1/2] Fix permissions for bind-mounted directories
# ===========================================
echo "[1/2] Fixing directory permissions..."

for dir in /app/plugins /app/data /app/logs; do
    if [ -d "$dir" ]; then
        chown -R pudel:pudel "$dir" 2>/dev/null || true
        chmod -R 755 "$dir" 2>/dev/null || true
    fi
done

echo "      Permissions fixed"

# ===========================================
# [2/2] Start the application
# ===========================================
echo "[2/2] Starting Pudel Bot..."

cd /app

# Sanitize environment variables
# Strip Windows carriage returns (\r) that may leak from .env files edited on Windows
# Strip literal quotes from JAVA_OPTS that Docker Compose may pass through from .env
POSTGRES_HOST=$(echo "${POSTGRES_HOST}" | tr -d '\r')
POSTGRES_PORT=$(echo "${POSTGRES_PORT}" | tr -d '\r')
POSTGRES_USER=$(echo "${POSTGRES_USER}" | tr -d '\r')
POSTGRES_PASS=$(echo "${POSTGRES_PASS}" | tr -d '\r')
POSTGRES_DB=$(echo "${POSTGRES_DB}" | tr -d '\r')
POSTGRES_SSL=$(echo "${POSTGRES_SSL}" | tr -d '\r')
POSTGRES_SSL_MODE=$(echo "${POSTGRES_SSL_MODE}" | tr -d '\r')
POSTGRES_SSL_CA_CERT=$(echo "${POSTGRES_SSL_CA_CERT}" | tr -d '\r')
POSTGRES_SSL_CLIENT_KEYSTORE=$(echo "${POSTGRES_SSL_CLIENT_KEYSTORE}" | tr -d '\r')
# The PKCS#12 password is read by PudelPgSSLFactory straight from the environment.
# It is never put on the java command line or into the JDBC URL, and never echoed.
export POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD="$(printf '%s' "${POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD}" | tr -d '\r')"
SERVER_PORT=$(echo "${SERVER_PORT}" | tr -d '\r')
JAVA_OPTS=$(echo "${JAVA_OPTS}" | tr -d '\r' | tr -d '"')

# Debug: Print resolved database configuration (password masked)
PASS_MASKED=$(echo "${POSTGRES_PASS}" | sed 's/./*/g')
echo "Database config: host=${POSTGRES_HOST:-unset}, port=${POSTGRES_PORT:-unset}, db=${POSTGRES_DB:-unset}, user=${POSTGRES_USER:-unset}, pass=${PASS_MASKED:-unset}"
echo "JAVA_OPTS: ${JAVA_OPTS}"

# Build Spring Boot arguments only for variables that are actually set
# This prevents overriding application.yml defaults with empty values
SPRING_ARGS=""

if [ -n "${POSTGRES_HOST}" ] && [ -n "${POSTGRES_PORT}" ] && [ -n "${POSTGRES_DB}" ]; then
    DB_URL="jdbc:postgresql://${POSTGRES_HOST}:${POSTGRES_PORT}/${POSTGRES_DB}"

    # Same two modes as scripts/start.sh, keyed on POSTGRES_SSL:
    #   false -> LOCAL:    bundled postgres on the private compose network, no TLS.
    #                      channelBinding is NOT set: PgJDBC refuses channelBinding=require
    #                      without TLS ("Channel Binding is required, but SSL is not in use").
    #   true  -> EXTERNAL: sslmode=verify-full + client certificate (mTLS) + SCRAM channel
    #                      binding. TLS is handled by Pudel's own SSLSocketFactory
    #                      (PudelPgSSLFactory, wired via sslfactory=), which loads the client
    #                      identity from a password-protected PKCS#12. Paths go in as JVM
    #                      system properties (-Dpudel.ssl.*, the factory has a no-arg
    #                      constructor); the password stays in the environment only.
    # EXTERNAL fails closed here as well: start.sh / update.sh pre-flight on the
    # host, but a manual `docker compose up` or an older update.sh reaches this
    # point unchecked.
    POSTGRES_SSL_LC=$(echo "${POSTGRES_SSL:-false}" | tr '[:upper:]' '[:lower:]')
    if [ "${POSTGRES_SSL_LC}" = "true" ]; then
        MODE_LC=$(echo "${POSTGRES_SSL_MODE}" | tr '[:upper:]' '[:lower:]')
        if [ "${MODE_LC}" != "verify-full" ]; then
            echo "FATAL: POSTGRES_SSL=true requires POSTGRES_SSL_MODE=verify-full (got '${POSTGRES_SSL_MODE:-unset}')." >&2
            exit 1
        fi
        for var in POSTGRES_SSL_CA_CERT POSTGRES_SSL_CLIENT_KEYSTORE; do
            path="${!var}"
            if [ -z "${path}" ]; then
                echo "FATAL: POSTGRES_SSL=true requires ${var} (see keys/README.md)." >&2
                exit 1
            fi
            # Check as the user the JVM will run as, not as root.
            if ! gosu pudel test -r "${path}"; then
                echo "FATAL: ${var}=${path} is missing or not readable by the 'pudel' user." >&2
                exit 1
            fi
        done
        if [ -z "${POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD}" ]; then
            echo "FATAL: POSTGRES_SSL=true requires POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD (PKCS#12 password)." >&2
            exit 1
        fi
        DB_URL="${DB_URL}?sslmode=verify-full&sslfactory=group.worldstandard.pudel.core.config.database.PudelPgSSLFactory&channelBinding=require"
        JAVA_OPTS="${JAVA_OPTS} -Dpudel.ssl.ca=${POSTGRES_SSL_CA_CERT} -Dpudel.ssl.keystore=${POSTGRES_SSL_CLIENT_KEYSTORE}"
        echo "Database TLS: EXTERNAL verify-full mTLS, channelBinding=require (ca=${POSTGRES_SSL_CA_CERT}, keystore=${POSTGRES_SSL_CLIENT_KEYSTORE})"
    else
        DB_URL="${DB_URL}?sslmode=${POSTGRES_SSL_MODE:-disable}"
        echo "Database TLS: LOCAL (sslmode=${POSTGRES_SSL_MODE:-disable})"
    fi

    SPRING_ARGS="${SPRING_ARGS} --spring.datasource.url=${DB_URL}"
fi

if [ -n "${POSTGRES_USER}" ]; then
    SPRING_ARGS="${SPRING_ARGS} --spring.datasource.username=${POSTGRES_USER}"
fi

if [ -n "${POSTGRES_PASS}" ]; then
    SPRING_ARGS="${SPRING_ARGS} --spring.datasource.password=${POSTGRES_PASS}"
fi

if [ -n "${SERVER_PORT}" ]; then
    SPRING_ARGS="${SPRING_ARGS} --server.port=${SERVER_PORT}"
fi

echo "Spring args: $(echo "${SPRING_ARGS}" | sed 's/--spring.datasource.password=[^ ]*/--spring.datasource.password=****/g')"

# Drop privileges and run as pudel user
# Note: JAVA_OPTS is intentionally unquoted to allow word splitting of JVM flags
exec gosu pudel java ${JAVA_OPTS} -jar app.jar ${SPRING_ARGS}

