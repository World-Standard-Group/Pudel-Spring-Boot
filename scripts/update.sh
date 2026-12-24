#!/bin/bash

# ===========================================
# Pudel Discord Bot - Update Script
# git pull → validate .env/keys → rebuild → restart → wait until healthy
#
# USAGE:
#   ./scripts/update.sh                  # update from main
#   ./scripts/update.sh develop          # update from a specific branch
#   ./scripts/update.sh --force [branch] # rebuild even when already up to date
#
# Non-interactive (CI/cron): without a TTY it never prompts; pass --force to
# rebuild an already up-to-date checkout. Exit code is non-zero when the
# pre-flight fails or the new container does not become healthy.
# PUDEL_HEALTH_TIMEOUT (seconds, default 300) bounds the health wait.
# ===========================================

set -e

# Colors for output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color

FORCE="false"
BRANCH="main"
for arg in "$@"; do
    case "$arg" in
        -f|--force) FORCE="true" ;;
        -*) echo -e "${RED}Unknown option: ${arg}${NC}"; exit 2 ;;
        *) BRANCH="$arg" ;;
    esac
done

# Run from the repository root regardless of the caller's directory.
cd "$(dirname "$0")/.."

echo -e "${BLUE}=========================================${NC}"
echo -e "${BLUE}   Pudel Discord Bot - Update           ${NC}"
echo -e "${BLUE}=========================================${NC}"

# Check prerequisites
if ! command -v docker &> /dev/null; then
    echo -e "${RED}Error: Docker is not installed.${NC}"
    exit 1
fi

if ! command -v git &> /dev/null; then
    echo -e "${RED}Error: Git is not installed.${NC}"
    exit 1
fi

# ===========================================
# [1/5] Pull latest code from Git
# ===========================================
# Skipped on the second pass: after pulling, this script re-executes the
# freshly pulled copy of itself (bash keeps running the old file otherwise),
# so the checks below are always the ones that match the pulled code.
if [ "${PUDEL_UPDATE_PULLED:-}" != "1" ]; then
    echo -e "\n${YELLOW}[1/5] Pulling latest changes (branch: ${BRANCH})...${NC}"
    git fetch origin "${BRANCH}"

    LOCAL=$(git rev-parse HEAD)
    REMOTE=$(git rev-parse "origin/${BRANCH}")

    if [ "$LOCAL" = "$REMOTE" ]; then
        echo -e "${GREEN}Already up to date!${NC}"
        if [ "$FORCE" != "true" ]; then
            if [ ! -t 0 ]; then
                echo -e "${GREEN}Nothing to do (non-interactive; pass --force to rebuild). Exiting.${NC}"
                exit 0
            fi
            read -p "Rebuild anyway? (y/n) " -n 1 -r
            echo
            if [[ ! $REPLY =~ ^[Yy]$ ]]; then
                echo -e "${GREEN}Nothing to do. Exiting.${NC}"
                exit 0
            fi
        fi
    else
        git pull origin "${BRANCH}"
        PUDEL_UPDATE_PULLED=1 exec bash "./scripts/update.sh" "$@"
    fi
else
    echo -e "\n${YELLOW}[1/5] Pulled (branch: ${BRANCH}) — continuing with the updated script.${NC}"
fi

# ===========================================
# [2/5] Validate .env + key material BEFORE touching the running container
# ===========================================
# Same checks as scripts/start.sh. Run in a subshell: the parsed values must
# not be exported into the `docker compose` calls below, where shell variables
# would override compose's own .env interpolation.
echo -e "\n${YELLOW}[2/5] Validating configuration...${NC}"
source ./scripts/lib/pudel-env.sh
if [ ! -f .env ]; then
    echo -e "${RED}Error: .env not found. Run ./scripts/start.sh for a first install.${NC}"
    exit 1
fi
if ! ( pudel_load_env .env && pudel_db_preflight ); then
    echo -e "${RED}Pre-flight failed — nothing was rebuilt; the running container was left untouched.${NC}"
    echo -e "${YELLOW}Fix .env / keys/, then re-run: ./scripts/update.sh --force ${BRANCH}${NC}"
    exit 1
fi
DB_MODE=$(pudel_load_env .env && pudel_db_mode)
OLLAMA_ENABLED=$(pudel_load_env .env && echo "${OLLAMA_ENABLED:-false}" | tr '[:upper:]' '[:lower:]')

COMPOSE_CMD="docker compose"
if [ "$DB_MODE" = "local" ]; then
    # Profile only makes `ps` list the bundled postgres; `up -d pudel` still
    # touches the pudel service alone (the database stays up).
    COMPOSE_CMD="${COMPOSE_CMD} --profile local"
fi
if [ "$OLLAMA_ENABLED" = "true" ]; then
    COMPOSE_CMD="${COMPOSE_CMD} --profile ollama"
    echo -e "${BLUE}Ollama profile detected — will include it in restart${NC}"
fi

# ===========================================
# [3/5] Rebuild the Docker image
# ===========================================
echo -e "\n${YELLOW}[3/5] Rebuilding Pudel Docker image...${NC}"
$COMPOSE_CMD build pudel

# ===========================================
# [4/5] Restart only the bot (database stays up)
# ===========================================
echo -e "\n${YELLOW}[4/5] Restarting Pudel container...${NC}"
$COMPOSE_CMD up -d pudel

# ===========================================
# [5/5] Wait until the new container is healthy
# ===========================================
echo -e "\n${YELLOW}[5/5] Waiting for Pudel to become healthy (timeout ${PUDEL_HEALTH_TIMEOUT:-300}s)...${NC}"
CID=$($COMPOSE_CMD ps -q pudel)
if [ -z "$CID" ] || ! pudel_wait_healthy "$CID" "${PUDEL_HEALTH_TIMEOUT:-300}"; then
    echo -e "\n${RED}=========================================${NC}"
    echo -e "${RED}   Update FAILED — Pudel is not running  ${NC}"
    echo -e "${RED}=========================================${NC}"
    echo -e "${YELLOW}Inspect: docker compose logs -f pudel${NC}"
    exit 1
fi

echo -e "\n${GREEN}=========================================${NC}"
echo -e "${GREEN}   Update completed successfully!        ${NC}"
echo -e "${GREEN}=========================================${NC}"

echo -e "\n${BLUE}Container status:${NC}"
$COMPOSE_CMD ps

echo -e "\n${BLUE}To view logs: ${YELLOW}docker compose logs -f pudel${NC}"
