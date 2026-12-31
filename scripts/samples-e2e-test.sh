#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0

# End-to-end test of the shopping cart samples, with PostgreSQL in Docker.
#
# Usage: scripts/samples-e2e-test.sh <grpc|replicated> <scala|java> <Pekko Projection version>
#
# The artifacts of that version must be available, for example with `sbt publishLocal publishM2`.
# Set GRPC_HOST if Docker containers can't reach the host at 127.0.0.1 with `--network host`.

set -euo pipefail

kind=$1
lang=$2
version=$3
grpc_host=${GRPC_HOST:-127.0.0.1}
samples=$(cd "$(dirname "$0")/../samples" && pwd)
cart_dir=$samples/$kind/shopping-cart-service-$lang
logs=$samples/target/e2e-$kind-$lang
cart_id=cart-$RANDOM
pids=()

mkdir -p "$logs"
# each service gets its own process group, so that forked JVMs are stopped too
set -m

cleanup() {
  status=$?
  for pid in ${pids[@]+"${pids[@]}"}; do kill -- "-$pid" 2>/dev/null || true; done
  wait 2>/dev/null || true
  (cd "$cart_dir" && docker compose down --volumes) || true
  if [ "$status" -eq 0 ]; then
    echo "PASSED: $kind $lang"
  else
    for log in "$logs"/*.log; do echo "==== $log"; tail -n 100 "$log"; done
    echo "FAILED: $kind $lang"
  fi
}
trap cleanup EXIT

build() {
  if [ "$lang" = scala ]; then
    (cd "$1" && sbt "-Dpekko-projection.version=$version" stage)
  else
    (cd "$1" && mvn -B -ntp -q "-Dpekko-projection.version=$version" compile)
  fi
}

# start <directory> <config resource> <log name>
start() {
  if [ "$lang" = scala ]; then
    (cd "$1" && exec target/universal/stage/bin/"$(basename "${1%-scala}")" "-Dconfig.resource=$2") \
      >"$logs/$3.log" 2>&1 &
  else
    (cd "$1" && exec mvn -B -ntp -q "-Dpekko-projection.version=$version" "-DAPP_CONFIG=$2" exec:exec) \
      >"$logs/$3.log" 2>&1 &
  fi
  pids+=($!)
}

# eventually <description> <command...>
eventually() {
  local description=$1
  shift
  for _ in $(seq 60); do
    if "$@" >/dev/null 2>&1; then
      echo "ok: $description"
      return
    fi
    sleep 1
  done
  echo "not ok: $description"
  exit 1
}

# call <port> <method> <request>
call() {
  docker run --rm --network host fullstorydev/grpcurl:v1.9.3 -d "$3" -plaintext "$grpc_host:$1" \
    "shoppingcart.ShoppingCartService/$2"
}

create_tables() {
  docker exec -i "$1" psql -v ON_ERROR_STOP=1 -U postgres -t <"$cart_dir/ddl-scripts/create_tables.sql" >/dev/null
}

# quantity_is <port> <quantity>
quantity_is() {
  call "$1" GetCart "{\"cartId\":\"$cart_id\"}" | grep -qE "\"quantity\": *$2\$"
}

checked_out() {
  call "$1" GetCart "{\"cartId\":\"$cart_id\"}" | grep -q '"checkedOut": *true'
}

add_item() {
  call "$1" AddItem "{\"cartId\":\"$2\", \"itemId\":\"socks\", \"quantity\":$3}"
}

(cd "$cart_dir" && docker compose up --wait)
build "$cart_dir"

case $kind in
  grpc)
    analytics_dir=$samples/grpc/shopping-analytics-service-$lang
    build "$analytics_dir"
    create_tables postgres_db
    start "$cart_dir" local1.conf cart
    eventually "cart service is started" grep -q "Shopping online" "$logs/cart.log"
    start "$analytics_dir" local1.conf analytics

    # carts with a total quantity of less than 10 are excluded by the producer filter
    add_item 8101 "small-$cart_id" 1
    add_item 8101 "$cart_id" 12
    call 8101 Checkout "{\"cartId\":\"$cart_id\"}"
    eventually "analytics service consumed the added item" \
      grep -q "consumed ItemQuantityAdjusted for cart $cart_id, changed 12 socks" "$logs/analytics.log"
    eventually "analytics service consumed the checkout" \
      grep -q "consumed CheckedOut for cart $cart_id" "$logs/analytics.log"
    if grep -q "small-$cart_id" "$logs/analytics.log"; then
      echo "not ok: the small cart should have been excluded by the producer filter"
      exit 1
    fi
    ;;
  replicated)
    create_tables postgres_db_1
    create_tables postgres_db_2
    start "$cart_dir" replica1-local1.conf replica1
    start "$cart_dir" replica2-local1.conf replica2
    eventually "replica 1 is started" grep -q "Shopping online" "$logs/replica1.log"
    eventually "replica 2 is started" grep -q "Shopping online" "$logs/replica2.log"

    add_item 8101 "$cart_id" 7
    eventually "added item is replicated from 1 to 2" quantity_is 8201 7
    call 8201 RemoveItem "{\"cartId\":\"$cart_id\", \"itemId\":\"socks\", \"quantity\":2}"
    eventually "removed item is replicated from 2 to 1" quantity_is 8101 5
    call 8101 Checkout "{\"cartId\":\"$cart_id\"}"
    eventually "cart is checked out in replica 1" checked_out 8101
    eventually "cart is checked out in replica 2" checked_out 8201
    ;;
  *)
    echo "Unknown kind of sample: $kind"
    exit 1
    ;;
esac
