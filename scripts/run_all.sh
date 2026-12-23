#!/usr/bin/env bash
# Roda todas as demos do Launcher e falha se alguma terminar com erro ou passar do tempo limite.
#
#   scripts/run_all.sh            # todas as demos
#   scripts/run_all.sh 2 4        # só a parte 2 de 4 (para dividir o CI em jobs paralelos)
#
# Compila com o Maven Wrapper antes, a menos que SKIP_COMPILE=1.
# O tempo limite por demo é de 120 s (DEMO_TIMEOUT para mudar), quando o comando timeout existe.
set -euo pipefail
cd "$(dirname "$0")/.."

shard=${1:-1}
total=${2:-1}
limit=${DEMO_TIMEOUT:-120}

if [ "${SKIP_COMPILE:-0}" != "1" ]; then
  ./mvnw -q -B compile
fi
[ -d target/classes ] || { echo "target/classes não existe: rode ./mvnw -q compile"; exit 1; }

launcher=$(find src/main/java -name Launcher.java | head -1)
package=$(sed -n 's/^package \(.*\);/\1/p' "$launcher")
ids=$(grep -o 'new Example("[^"]*"' "$launcher" | sed 's/new Example("//; s/"//')

runner=""
if command -v timeout >/dev/null 2>&1; then
  runner="timeout $limit"
fi

i=0; ran=0; failed=""
for id in $ids; do
  i=$((i + 1))
  if [ $(( (i - 1) % total )) -ne $(( shard - 1 )) ]; then
    continue
  fi
  start=$(date +%s)
  if $runner java -cp target/classes "$package.Launcher" "$id" > /tmp/run_all_$$.out 2>&1; then
    printf '  ok    %-4s %3ss\n' "$id" $(( $(date +%s) - start ))
  else
    code=$?
    printf '  FALHA %-4s (código %s)\n' "$id" "$code"
    tail -5 /tmp/run_all_$$.out | sed 's/^/        /'
    failed="$failed $id"
  fi
  ran=$((ran + 1))
done
rm -f /tmp/run_all_$$.out

echo "$ran demos rodadas (parte $shard de $total), falhas:${failed:- nenhuma}"
[ -z "$failed" ]
