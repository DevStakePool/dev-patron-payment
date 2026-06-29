#!/bin/bash
#
# Build the unsigned payout TX for an epoch. Writes tx.unsigned (a Cardano text-envelope file)
# ready to be signed with a Ledger via ./sign-and-submit.sh
#
# Usage: ./start.sh <epoch>

set -euo pipefail

if command -v /usr/libexec/java_home >/dev/null 2>&1 && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
  JAVA="$(/usr/libexec/java_home -v 21)/bin/java"
else
  JAVA="java"
fi

"$JAVA" -jar target/dev-patron-payment-full-0.0.1-SNAPSHOT.jar \
  -c patrons.csv \
  -m "DEV pool patron rewards for epoch ${1:?usage: ./start.sh <epoch>}" \
  -o tx.unsigned

echo
echo "Unsigned TX written to tx.unsigned"
echo "Next: sign it with your Ledger and submit ->  ./sign-and-submit.sh sign-submit"
