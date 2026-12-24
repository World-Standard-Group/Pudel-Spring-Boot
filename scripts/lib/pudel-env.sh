#!/bin/bash
# ===========================================
# Pudel - shared deploy helpers (sourced, not executed)
#
# Used by scripts/start.sh (first install) and scripts/update.sh (updates) so
# both run the exact same .env parsing and database pre-flight before any
# container is created or replaced. The in-container counterpart is
# scripts/docker-entrypoint.sh, which re-checks and fails closed.
#
# Functions return non-zero instead of exiting; callers decide what to do.
# ===========================================

: "${RED:=\033[0;31m}"
: "${GREEN:=\033[0;32m}"
: "${YELLOW:=\033[1;33m}"
: "${BLUE:=\033[0;34m}"
: "${NC:=\033[0m}"

# Exports every KEY=value from an env file into the current shell, the way
# compose reads it: CRs stripped, comments/blank lines skipped, one pair of
# surrounding double or single quotes removed. JAVA_OPTS is skipped (spaces).
# Call it in a subshell when the exported values must not leak into later
# `docker compose` calls (shell variables override .env interpolation).
pudel_load_env() {
    local file="${1:-.env}" line key value
    [ -f "$file" ] || { echo -e "${RED}Error: ${file} not found.${NC}"; return 1; }
    while IFS= read -r line || [ -n "$line" ]; do
        line="${line%$'\r'}"
        [[ "$line" =~ ^#.*$ ]] && continue
        [[ -z "$line" ]] && continue
        key="${line%%=*}"
        value="${line#*=}"
        [[ -z "$key" ]] && continue
        [[ "$key" == "JAVA_OPTS" ]] && continue
        if [[ "$value" =~ ^\'.*\'$ ]]; then
            value="${value:1:${#value}-2}"
        else
            value="${value%\"}"
            value="${value#\"}"
        fi
        export "$key"="$value"
    done < "$file"
}

# Prints "external" when POSTGRES_SSL=true (case-insensitive), else "local".
pudel_db_mode() {
    local ssl_lc
    ssl_lc=$(echo "${POSTGRES_SSL:-false}" | tr '[:upper:]' '[:lower:]')
    if [ "$ssl_lc" = "true" ]; then echo external; else echo local; fi
}

# Validates the database settings already loaded into the environment.
#   LOCAL:    nothing to check (bundled postgres, no TLS).
#   EXTERNAL: verify-full, a real remote host, no legacy PEM variables, CA +
#             PKCS#12 present on the host, password set, and (with openssl on
#             the host) the PKCS#12 opens with that password and holds a
#             client certificate that has not expired.
# Paths in .env are container paths; /app/keys maps back to ./keys.
pudel_db_preflight() {
    if [ "$(pudel_db_mode)" != "external" ]; then
        echo -e "${BLUE}Database mode: LOCAL (bundled postgres container, no SSL)${NC}"
        return 0
    fi
    echo -e "${BLUE}Database mode: EXTERNAL (verify-full mTLS to ${POSTGRES_HOST:-<POSTGRES_HOST unset>})${NC}"

    local mode_lc
    mode_lc=$(echo "${POSTGRES_SSL_MODE:-}" | tr '[:upper:]' '[:lower:]')
    if [ "$mode_lc" != "verify-full" ]; then
        echo -e "${RED}Error: external Postgres requires POSTGRES_SSL_MODE=verify-full (got '${POSTGRES_SSL_MODE:-unset}').${NC}"
        return 1
    fi
    if [ -z "${POSTGRES_HOST}" ] || [ "${POSTGRES_HOST}" = "localhost" ] || [ "${POSTGRES_HOST}" = "postgres" ]; then
        echo -e "${RED}Error: set POSTGRES_HOST to your external database host (not '${POSTGRES_HOST:-unset}').${NC}"
        return 1
    fi

    # The PEM client cert + PKCS#8 key pair was replaced by one PKCS#12 bundle.
    if [ -n "${POSTGRES_SSL_CLIENT_CERT}${POSTGRES_SSL_CLIENT_KEY}" ]; then
        echo -e "${RED}Error: POSTGRES_SSL_CLIENT_CERT / POSTGRES_SSL_CLIENT_KEY are no longer used.${NC}"
        echo -e "${YELLOW}Bundle them into a password-protected PKCS#12 (openssl prompts for the password):${NC}"
        echo -e "  openssl pkey -inform DER -in keys/client.pk8 -out keys/client.key"
        echo -e "  openssl pkcs12 -export -name pudel -in keys/client.crt -inkey keys/client.key -out keys/client.p12"
        echo -e "  rm keys/client.key keys/client.pk8"
        echo -e "${YELLOW}then in .env remove those two lines and set:${NC}"
        echo -e "  POSTGRES_SSL_CLIENT_KEYSTORE=/app/keys/client.p12"
        echo -e "  POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD=<the export password>"
        return 1
    fi

    local missing="" var path host_path m
    for var in POSTGRES_SSL_CA_CERT POSTGRES_SSL_CLIENT_KEYSTORE; do
        path="${!var}"
        if [ -z "$path" ]; then
            missing="${missing} ${var}(unset)"
            continue
        fi
        host_path="${path/#\/app\/keys/keys}"
        [ -f "$host_path" ] || missing="${missing} ${host_path}(${var})"
    done
    [ -n "${POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD}" ] || missing="${missing} POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD(unset)"
    if [ -n "$missing" ]; then
        echo -e "${RED}Error: verify-full mTLS requires the server CA, the client PKCS#12 and its password:${NC}"
        for m in $missing; do echo -e "  ${RED}- ${m}${NC}"; done
        echo -e "${YELLOW}See keys/README.md for how to generate/place them.${NC}"
        return 1
    fi

    # Open the PKCS#12 with the configured password (MAC + decryption) and check
    # the client certificate's validity window, so a bad keystore fails here
    # instead of at the first JDBC connection inside the container.
    if command -v openssl &> /dev/null; then
        local ks_host="${POSTGRES_SSL_CLIENT_KEYSTORE/#\/app\/keys/keys}" p12_opts="" client_cert
        if ! openssl pkcs12 -in "$ks_host" -noout -passin env:POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD 2>/dev/null; then
            # OpenSSL 3 needs -legacy for RC2/3DES-encrypted bundles exported by older tools.
            if openssl pkcs12 -legacy -in "$ks_host" -noout -passin env:POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD 2>/dev/null; then
                p12_opts="-legacy"
            else
                echo -e "${RED}Error: cannot open ${ks_host} with POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD (wrong password or not a PKCS#12 file).${NC}"
                return 1
            fi
        fi
        client_cert=$(openssl pkcs12 $p12_opts -in "$ks_host" -clcerts -nokeys -passin env:POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD 2>/dev/null || true)
        if ! printf '%s\n' "$client_cert" | grep -q "BEGIN CERTIFICATE"; then
            echo -e "${RED}Error: ${ks_host} holds no client certificate for its private key.${NC}"
            return 1
        fi
        if ! printf '%s\n' "$client_cert" | openssl x509 -noout -checkend 0 > /dev/null 2>&1; then
            echo -e "${RED}Error: the client certificate in ${ks_host} has expired.${NC}"
            return 1
        fi
        if ! printf '%s\n' "$client_cert" | openssl x509 -noout -checkend 2592000 > /dev/null 2>&1; then
            echo -e "${YELLOW}Warning: the client certificate in ${ks_host} expires within 30 days.${NC}"
        fi
    else
        echo -e "${YELLOW}Warning: openssl not found on the host - skipping the PKCS#12 pre-flight (the container still validates it on connect).${NC}"
    fi
    echo -e "${GREEN}External mTLS material verified (CA + PKCS#12) — postgres container will be skipped.${NC}"
}

# Waits until the freshly (re)created container reports healthy. Fails fast
# when it exits, restarts (restart: unless-stopped turns an entrypoint FATAL
# into a restart loop) or turns unhealthy, and prints its recent log.
# Restarts are counted from the call, so an unchanged container that `up -d`
# did not recreate is not blamed for restarts from before this deploy.
#   $1 container id/name   $2 timeout seconds (default 300)
pudel_wait_healthy() {
    local cid="$1" timeout="${2:-300}" deadline state status health restarts baseline
    deadline=$((SECONDS + timeout))
    baseline=$(docker inspect -f '{{.RestartCount}}' "$cid" 2>/dev/null) || baseline=0
    while :; do
        state=$(docker inspect -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}} {{.RestartCount}}' "$cid" 2>/dev/null) || state="missing none 0"
        read -r status health restarts <<< "$state"
        if [ "$health" = "healthy" ]; then
            echo -e "${GREEN}Container is healthy.${NC}"
            return 0
        fi
        if [ "$status" != "running" ] || [ "${restarts:-0}" -gt "${baseline:-0}" ] || [ "$health" = "unhealthy" ]; then
            echo -e "${RED}Error: container failed to start (status=${status}, health=${health}, restarts since deploy=$((${restarts:-0} - ${baseline:-0}))).${NC}"
            break
        fi
        if [ "$health" = "none" ] && [ $((deadline - SECONDS)) -le $((timeout - 30)) ]; then
            echo -e "${YELLOW}No healthcheck defined; container has stayed up for 30s.${NC}"
            return 0
        fi
        if [ "$SECONDS" -ge "$deadline" ]; then
            echo -e "${RED}Error: container not healthy after ${timeout}s (status=${status}, health=${health}).${NC}"
            break
        fi
        sleep 5
    done
    echo -e "${YELLOW}Last log lines:${NC}"
    docker logs --tail 40 "$cid" 2>&1 | sed 's/^/  /'
    return 1
}
