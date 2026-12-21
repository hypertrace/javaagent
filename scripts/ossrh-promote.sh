#!/usr/bin/env bash
# Promote an OSSRH staging repo to the Maven Central Publisher Portal.
# Gradle uploads to the staging API; this script releases that upload.
#
# Sonatype names the repo {user}/{uploader-ip}/org.hypertrace--default-repository.
# The uploader IP can differ from curl's egress address, so search with ip=any
# and promote the single open repo instead of relying on the caller's IP.
#
# Usage: ossrh-promote.sh [SERVICE_VERSION]
#        ossrh-promote.sh --snapshot-open <output-file>
set -euo pipefail

PROFILE_ID="${OSSRH_PROFILE_ID:-org.hypertrace}"
OSSRH_BASE="https://ossrh-staging-api.central.sonatype.com"
PORTAL_BASE="https://central.sonatype.com"
POLL_INTERVAL_SEC="${OSSRH_POLL_INTERVAL_SEC:-15}"
POLL_TIMEOUT_SEC="${OSSRH_POLL_TIMEOUT_SEC:-1200}"
AUTOMATIC_MAX_TIME_SEC="${OSSRH_AUTOMATIC_MAX_TIME_SEC:-600}"

SERVICE_VERSION="${1:-}"

resolve_creds() {
  OSSRH_USER="${ORG_GRADLE_PROJECT_ossrhUsername:-}"
  OSSRH_PASS="${ORG_GRADLE_PROJECT_ossrhPassword:-}"
  if [ -z "${OSSRH_USER}" ] || [ -z "${OSSRH_PASS}" ]; then
    echo "ERROR: set ORG_GRADLE_PROJECT_ossrhUsername and ORG_GRADLE_PROJECT_ossrhPassword" >&2
    exit 1
  fi
}

ensure_dependencies() {
  local dependency
  for dependency in jq python3; do
    if ! command -v "${dependency}" >/dev/null 2>&1; then
      echo "ERROR: required command not found: ${dependency}" >&2
      exit 1
    fi
  done
}

bearer_token() {
  printf '%s:%s' "${OSSRH_USER}" "${OSSRH_PASS}" | base64 | tr -d '\n'
}

maven_central_jar_exists() {
  local version="$1"
  local url="https://repo1.maven.org/maven2/org/hypertrace/agent/javaagent/${version}/javaagent-${version}.jar"
  local code
  code="$(curl -sS -o /dev/null -w '%{http_code}' "${url}" || echo 000)"
  [ "${code}" = "200" ]
}

search_repos() {
  local auth="$1"
  local out_file="$2"
  local ip_mode="${3:-any}"
  local code body_file
  body_file="$(mktemp)"
  code="$(curl -sS -o "${body_file}" -w '%{http_code}' \
    -H "Authorization: Bearer ${auth}" \
    "${OSSRH_BASE}/manual/search/repositories?ip=${ip_mode}&profile_id=${PROFILE_ID}" || echo 000)"
  cp "${body_file}" "${out_file}"
  rm -f "${body_file}"
  if [ "${code}" != "200" ]; then
    echo "ERROR: OSSRH search failed HTTP ${code} (ip=${ip_mode})" >&2
    cat "${out_file}" >&2 || true
    exit 1
  fi
  jq . "${out_file}"
}

previous_open_repo_keys() {
  if [ -n "${OSSRH_OPEN_BEFORE_FILE:-}" ]; then
    cat "${OSSRH_OPEN_BEFORE_FILE}"
  else
    echo '[]'
  fi
}

open_repo_count() {
  local json_file="$1"
  jq -r --argjson previous "$(previous_open_repo_keys)" '
    [
      .repositories[]?
      | select(.state == "open")
      | select(.key as $key | ($previous | index($key)) == null)
    ]
    | length
  ' "${json_file}"
}

first_open_repo_key() {
  local json_file="$1"
  jq -r --argjson previous "$(previous_open_repo_keys)" '
    [
      .repositories[]?
      | select(.state == "open")
      | select(.key as $key | ($previous | index($key)) == null)
      | .key
    ]
    | first // empty
  ' "${json_file}"
}

first_portal_deployment_id() {
  local json_file="$1"
  local repo_key="${2:-}"
  jq -r --arg repo_key "${repo_key}" '
    [
      .repositories[]?
      | select($repo_key == "" or .key == $repo_key)
      | select(.portal_deployment_id != null and .portal_deployment_id != "")
      | .portal_deployment_id
    ]
    | first // empty
  ' "${json_file}"
}

# POST upload; writes body to $3, returns HTTP code via echo (does not exit).
upload_promote() {
  local auth="$1"
  local url="$2"
  local body_file="$3"
  local max_time="${4:-0}"
  local -a curl_args=( -sS -o "${body_file}" -w '%{http_code}' -X POST
    -H "Authorization: Bearer ${auth}" )
  if [ "${max_time}" -gt 0 ]; then
    curl_args+=( --max-time "${max_time}" )
  fi
  set +e
  local code
  code="$(curl "${curl_args[@]}" "${url}")"
  local curl_rc=$?
  set -e
  if [ "${curl_rc}" -eq 28 ]; then
    echo "timeout"
    return 0
  fi
  if [ "${curl_rc}" -ne 0 ] && [ -z "${code}" ]; then
    echo "000"
    return 0
  fi
  echo "${code}"
}

publisher_status() {
  local auth="$1"
  local deployment_id="$2"
  local body_file="$3"
  local code
  code="$(curl -sS -o "${body_file}" -w '%{http_code}' -X POST \
    -H "Authorization: Bearer ${auth}" \
    "${PORTAL_BASE}/api/v1/publisher/status?id=${deployment_id}" || echo 000)"
  echo "${code}"
}

publish_validated_deployment() {
  local auth="$1"
  local deployment_id="$2"
  local body_file="$3"
  local code
  code="$(curl -sS -o "${body_file}" -w '%{http_code}' -X POST \
    -H "Authorization: Bearer ${auth}" \
    "${PORTAL_BASE}/api/v1/publisher/deployment/${deployment_id}" || echo 000)"
  echo "${code}"
}

poll_until_published() {
  local auth="$1"
  local deployment_id="$2"
  local deadline=$((SECONDS + POLL_TIMEOUT_SEC))
  local status_file state code published_tried=0

  echo "Polling Central Publisher status for deployment ${deployment_id} (timeout ${POLL_TIMEOUT_SEC}s)"
  while [ "${SECONDS}" -lt "${deadline}" ]; do
    status_file="$(mktemp)"
    code="$(publisher_status "${auth}" "${deployment_id}" "${status_file}")"
    if [ "${code}" != "200" ]; then
      echo "WARN: publisher status HTTP ${code}" >&2
      cat "${status_file}" >&2 || true
      rm -f "${status_file}"
      sleep "${POLL_INTERVAL_SEC}"
      continue
    fi
    state="$(jq -r '.deploymentState // empty' "${status_file}")"
    echo "Publisher status: ${state}"
    case "${state}" in
      PUBLISHED)
        cat "${status_file}"
        rm -f "${status_file}"
        echo "OSSRH promote complete: PUBLISHED"
        return 0
        ;;
      FAILED)
        echo "ERROR: Central Publisher deployment FAILED" >&2
        cat "${status_file}" >&2
        rm -f "${status_file}"
        return 1
        ;;
      VALIDATED)
        if [ "${published_tried}" -eq 0 ]; then
          echo "Deployment VALIDATED; requesting publish via Portal API"
          local pub_body
          pub_body="$(mktemp)"
          code="$(publish_validated_deployment "${auth}" "${deployment_id}" "${pub_body}")"
          if [ "${code}" != "204" ] && [ "${code}" != "200" ]; then
            echo "ERROR: publish deployment HTTP ${code}" >&2
            cat "${pub_body}" >&2 || true
            rm -f "${pub_body}" "${status_file}"
            return 1
          fi
          rm -f "${pub_body}"
          published_tried=1
        fi
        ;;
      PENDING|VALIDATING|PUBLISHING|"")
        ;;
      *)
        echo "WARN: unexpected deploymentState=${state}" >&2
        cat "${status_file}" >&2 || true
        ;;
    esac
    rm -f "${status_file}"
    sleep "${POLL_INTERVAL_SEC}"
  done
  echo "ERROR: timed out waiting for deployment ${deployment_id} to reach PUBLISHED" >&2
  return 1
}

resolve_creds
ensure_dependencies

AUTH="$(bearer_token)"
SEARCH_JSON="$(mktemp)"
BODY="$(mktemp)"
trap 'rm -f "${SEARCH_JSON}" "${BODY}"' EXIT

if [ "${SERVICE_VERSION}" = "--snapshot-open" ]; then
  if [ "$#" -ne 2 ] || [ -z "${2:-}" ]; then
    echo "ERROR: usage: ossrh-promote.sh --snapshot-open <output-file>" >&2
    exit 1
  fi
  echo "Recording pre-existing open OSSRH staging repos (profile_id=${PROFILE_ID})"
  search_repos "${AUTH}" "${SEARCH_JSON}" any
  jq '[.repositories[]? | select(.state == "open") | .key]' "${SEARCH_JSON}" > "$2"
  echo "Recorded $(jq length "$2") pre-existing open repo(s)"
  exit 0
fi

if [ -n "${SERVICE_VERSION}" ] && maven_central_jar_exists "${SERVICE_VERSION}"; then
  echo "javaagent-${SERVICE_VERSION}.jar already on Maven Central — OK"
  exit 0
fi

echo "Searching OSSRH staging repos ip=any (profile_id=${PROFILE_ID})"
search_repos "${AUTH}" "${SEARCH_JSON}" any
OPEN_COUNT="$(open_repo_count "${SEARCH_JSON}")"
echo "New open repos: ${OPEN_COUNT}"

REPO_KEY=""
if [ "${OPEN_COUNT}" = "1" ]; then
  REPO_KEY="$(first_open_repo_key "${SEARCH_JSON}")"
elif [ "${OPEN_COUNT}" = "0" ]; then
  TOTAL_OPEN_COUNT="$(jq '[.repositories[]? | select(.state == "open")] | length' "${SEARCH_JSON}")"
  if [ "${TOTAL_OPEN_COUNT}" = "0" ]; then
    echo "No open staging repo listed; promoting defaultRepository/${PROFILE_ID}"
  else
    echo "ERROR: no new open staging repo found; ${TOTAL_OPEN_COUNT} pre-existing open repo(s) left untouched." >&2
    exit 1
  fi
else
  echo "ERROR: ${OPEN_COUNT} open staging repos remain after excluding pre-existing repos. Inspect them and leave only the repo for this publish before retrying." >&2
  jq '.repositories[]? | select(.state == "open") | {key, state}' "${SEARCH_JSON}" >&2
  exit 1
fi

# Repository keys contain slashes (user/ip/name) and must be percent-encoded in the path.
urlencode() {
  python3 -c 'import urllib.parse,sys; print(urllib.parse.quote(sys.argv[1], safe=""))' "$1"
}

if [ -n "${REPO_KEY}" ]; then
  REPO_KEY_ENC="$(urlencode "${REPO_KEY}")"
  UPLOAD_URL_BASE="${OSSRH_BASE}/manual/upload/repository/${REPO_KEY_ENC}"
  echo "Promoting repository key=${REPO_KEY}"
else
  UPLOAD_URL_BASE="${OSSRH_BASE}/manual/upload/defaultRepository/${PROFILE_ID}"
  echo "No repository key in search; falling back to defaultRepository/${PROFILE_ID}"
fi

# Automatic publication can time out while large artifacts are validated.
echo "Trying publishing_type=automatic (max-time ${AUTOMATIC_MAX_TIME_SEC}s)"
CODE="$(upload_promote "${AUTH}" \
  "${UPLOAD_URL_BASE}?publishing_type=automatic" \
  "${BODY}" \
  "${AUTOMATIC_MAX_TIME_SEC}")"

if [ "${CODE}" = "200" ] || [ "${CODE}" = "201" ] || [ "${CODE}" = "204" ]; then
  echo "OSSRH automatic promote HTTP ${CODE}"
  cat "${BODY}" || true
  echo
  if [ -n "${SERVICE_VERSION}" ] && maven_central_jar_exists "${SERVICE_VERSION}"; then
    echo "Confirmed javaagent-${SERVICE_VERSION}.jar on Maven Central"
  fi
  exit 0
fi

echo "Automatic promote did not succeed (result=${CODE}); body:" >&2
cat "${BODY}" >&2 || true
echo >&2

# Fall back to an asynchronous Portal upload and poll it to completion.
echo "Retrying with publishing_type=portal_api"
: > "${BODY}"
CODE="$(upload_promote "${AUTH}" \
  "${UPLOAD_URL_BASE}?publishing_type=portal_api" \
  "${BODY}" \
  0)"

if [ "${CODE}" != "200" ] && [ "${CODE}" != "201" ] && [ "${CODE}" != "204" ]; then
  echo "ERROR: OSSRH portal_api promote HTTP ${CODE}" >&2
  cat "${BODY}" >&2 || true
  echo >&2
  exit 1
fi
echo "OSSRH portal_api promote HTTP ${CODE}"
cat "${BODY}" || true
echo

# Prefer the deployment ID from the upload body, then refreshed search.
DEPLOYMENT_ID="$(tr -d '[:space:]' < "${BODY}" || true)"
if ! [[ "${DEPLOYMENT_ID}" =~ ^[0-9a-fA-F-]{36}$ ]]; then
  DEPLOYMENT_ID=""
fi
if [ -z "${DEPLOYMENT_ID}" ]; then
  echo "Refreshing search for portal_deployment_id"
  search_repos "${AUTH}" "${SEARCH_JSON}" any
  DEPLOYMENT_ID="$(first_portal_deployment_id "${SEARCH_JSON}" "${REPO_KEY}")"
fi
if [ -z "${DEPLOYMENT_ID}" ]; then
  echo "ERROR: portal_api upload succeeded but no portal_deployment_id found" >&2
  exit 1
fi

poll_until_published "${AUTH}" "${DEPLOYMENT_ID}"
