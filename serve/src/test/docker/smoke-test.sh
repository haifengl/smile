#!/usr/bin/env bash
#
# Smoke test for a built smile-serve container image (any of the published flavors).
#
#   serve/src/test/docker/smoke-test.sh IMAGE [--flavor full|micro] [--port N] [--timeout SECONDS]
#                                             [--gpus SPEC] [--env KEY=VALUE]... [--keep]
#
# Starts IMAGE with a few tiny models (a random forest, LDA, and a logistic-regression ONNX model), waits for it to
# become healthy and checks the API:
#   all flavors  health, Prometheus metrics, web UI, model list, SMILE prediction with SHAP, LDA prediction (native
#                BLAS/LAPACK), ONNX inference
#   all flavors  the stateful auth/user and conversation endpoints (database) live in the separate smile-chat
#                container, so a standalone serve image must return 404 for them
#   micro        the chat completion route is compiled out (404); in the full flavors the stateless route exists but
#                with no chat model loaded a valid request is rejected with 503
#
# --gpus SPEC passes `--gpus SPEC` to docker run (e.g. `device=1`); --env sets container environment variables.
#
# Examples:
#   serve/src/test/docker/smoke-test.sh quarkus/smile-serve-native
#   serve/src/test/docker/smoke-test.sh quarkus/smile-serve-micro --flavor micro
#
# Needs docker, curl and python3 on the host. Exit status is 0 only if every check passes.
set -u

FLAVOR=full
PORT=18080
TIMEOUT=120
HF_HOME_DIR=
KEEP=0
GPUS=
ENVS=()
IMAGE=${1:-}
if [ -z "$IMAGE" ] || [ "${IMAGE#-}" != "$IMAGE" ]; then
    sed -n '3,27p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
fi
shift
while [ $# -gt 0 ]; do
    case "$1" in
        --flavor) FLAVOR=$2; shift 2 ;;
        --port) PORT=$2; shift 2 ;;
        --timeout) TIMEOUT=$2; shift 2 ;;
        --hf-home) HF_HOME_DIR=$2; shift 2 ;;
        --gpus) GPUS=$2; shift 2 ;;
        --env) ENVS+=("$2"); shift 2 ;;
        --keep) KEEP=1; shift ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done
case "$FLAVOR" in full|micro) ;; *) echo "--flavor must be full or micro" >&2; exit 2 ;; esac

HERE=$(cd "$(dirname "$0")" && pwd)
NAME="smile-smoke-$$"
WORK=$(mktemp -d)
BASE="http://localhost:$PORT"
V1="$BASE/v1"
API="$BASE/api/v1"
PASS=0
FAIL=0

cleanup() {
    if [ "$KEEP" = 1 ]; then
        echo "kept container $NAME (port $PORT) and models in $WORK"
    else
        docker rm -f "$NAME" >/dev/null 2>&1
        rm -rf "$WORK" 2>/dev/null || docker run --rm -v "$WORK":/w --entrypoint sh "$IMAGE" -c 'rm -rf /w/*' >/dev/null 2>&1
        rmdir "$WORK" 2>/dev/null
    fi
}
trap cleanup EXIT

ok()   { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
bad()  { FAIL=$((FAIL + 1)); printf '  FAIL  %s%s\n' "$1" "${2:+  ($2)}"; }

# http_status NAME EXPECTED_STATUS curl-args...
http_status() {
    local name=$1 expect=$2; shift 2
    local code
    code=$(curl -s -o /dev/null -w '%{http_code}' "$@")
    if [ "$code" = "$expect" ]; then ok "$name"; else bad "$name" "HTTP $code, expected $expect"; fi
}

# json_check NAME PYTHON_EXPR curl-args...   (the response is available as `d`; the expression must be truthy)
json_check() {
    local name=$1 expr=$2; shift 2
    local body
    body=$(curl -s --max-time 120 "$@")
    if printf '%s' "$body" | python3 -c "import sys,json; d=json.load(sys.stdin); sys.exit(0 if ($expr) else 1)" 2>/dev/null; then
        ok "$name"
    else
        bad "$name" "unexpected response: $(printf '%s' "$body" | head -c 160)"
    fi
}

SAMPLE='{"sepallength":6.7,"sepalwidth":3.0,"petallength":5.2,"petalwidth":2.3}'
JSON='Content-Type: application/json'

# --- models: reuse the unit-test random forest, LDA, and logistic-regression ONNX models
cp "$HERE/../resources/model/iris_random_forest.sml" "$HERE/../resources/model/iris_lda.sml" "$HERE/../resources/model/logreg_iris.onnx" "$WORK/"
chmod -R a+rwX "$WORK"

echo "== $IMAGE ($FLAVOR flavor) on port $PORT"
RUN_ARGS=(-d --name "$NAME" -u root -p "$PORT:8080" -v "$WORK":/model)
[ -n "$HF_HOME_DIR" ] && RUN_ARGS+=(-v "$HF_HOME_DIR":/model/huggingface:ro)
[ -n "$GPUS" ] && RUN_ARGS+=(--gpus "$GPUS")
for e in "${ENVS[@]+"${ENVS[@]}"}"; do RUN_ARGS+=(-e "$e"); done
if ! docker run "${RUN_ARGS[@]}" "$IMAGE" >/dev/null; then echo "could not start the container" >&2; exit 1; fi

STARTED=0
for _ in $(seq 1 "$TIMEOUT"); do
    if curl -sf "$BASE/q/health" >/dev/null 2>&1; then STARTED=1; break; fi
    if [ "$(docker inspect -f '{{.State.Running}}' "$NAME" 2>/dev/null)" != true ]; then break; fi
    sleep 1
done
if [ "$STARTED" != 1 ]; then
    echo "the service did not become healthy within ${TIMEOUT}s; container log:" >&2
    docker logs "$NAME" 2>&1 | tail -40 >&2
    exit 1
fi
printf '  startup: %s\n' "$(docker logs "$NAME" 2>&1 | grep -o 'started in [0-9.]*s' | head -1)"

# --- checks common to every flavor
http_status "health" 200 "$BASE/q/health"
METRICS_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/q/metrics")
if [ "$METRICS_CODE" = "200" ]; then
    if curl -s "$BASE/q/metrics" | grep -q '^# HELP'; then ok "prometheus metrics (/q/metrics)"; else bad "prometheus metrics (/q/metrics)"; fi
elif [ "$METRICS_CODE" = "404" ]; then
    ok "prometheus metrics (/q/metrics omitted without metrics plugin)"
else
    bad "prometheus metrics (/q/metrics)" "HTTP $METRICS_CODE"
fi
http_status "web UI" 200 "$BASE/"
json_check  "model list has the SMILE and ONNX models" \
    "{'iris_random_forest','iris_lda','logreg_iris'} <= {m['id'] for m in d['data']}" "$V1/models"
json_check  "random forest prediction with SHAP" \
    "d['prediction']==2 and len(d['probabilities'])==3 and d['explanations']['shap']" \
    -X POST -H "$JSON" -d "$SAMPLE" "$V1/smile/iris_random_forest?explain=true"
json_check  "LDA prediction (native BLAS/LAPACK)" \
    "d['prediction']==2 and abs(sum(d['probabilities'])-1)<0.01" \
    -X POST -H "$JSON" -d "$SAMPLE" "$V1/smile/iris_lda"
json_check  "LDA prediction with KernelSHAP" \
    "d['prediction']==2 and d['explanations']['shap'] and len(d['explanations']['shap'])==3" \
    -X POST -H "$JSON" -d "$SAMPLE" "$V1/smile/iris_lda?explain=true&samples=32&ridge=1e-6"
json_check  "ONNX model info" "d['id']=='logreg_iris' and d['inputs'][0]['name']=='float_input'" "$V1/onnx/logreg_iris"
json_check  "ONNX inference (ONNX Runtime)" "len(d['label'])==3" \
    -X POST -H "$JSON" -d '{"float_input":[1,2,3,4,5,6]}' "$V1/onnx/logreg_iris"

# --- flavor specific
# The stateful auth + conversation stack lives in the separate smile-chat container since the
# serve/chat decompose; a standalone serve image must NOT expose these endpoints (404) in any
# flavor. The chat completion route, in contrast, stays in serve: it is compiled out of the
# micro flavor (404) and present in the full flavors, where - with no chat model loaded - a
# valid request is rejected with 503 and an invalid one with 400 (request validation runs
# before availability).
http_status "no user endpoint (404)" 404 "$API/users/me"
http_status "no conversation endpoint (404)" 404 "$API/conversations"
if [ "$FLAVOR" = "micro" ]; then
    http_status "no chat endpoint (404)" 404 -X POST -H "$JSON" -d '{"model":"x","messages":[{"role":"user","content":"hi"}]}' "$V1/chat/completions"
else
    # Valid request, no model loaded -> 503 (the chat engine lives in smile-chat / GPU serve).
    http_status "chat unavailable without a model (503)" 503 -X POST -H "$JSON" \
        -d '{"model":"x","messages":[{"role":"user","content":"hi"}]}' "$V1/chat/completions"
fi
json_check  "model list has no LLM" "all(m['kind']!='LLM' for m in d['data'])" "$V1/models"

# --- the log must be free of errors
ERRORS=$(docker logs "$NAME" 2>&1 | grep -E ' ERROR ' | head -3)
if [ -z "$ERRORS" ]; then ok "no ERROR lines in the container log"; else bad "no ERROR lines in the container log" "$ERRORS"; fi

echo "== $PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
