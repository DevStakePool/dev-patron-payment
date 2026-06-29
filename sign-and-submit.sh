#!/usr/bin/env bash
#
# Sign an unsigned Cardano TX with a Ledger via cardano-hw-cli, then submit through Koios.
#
# This replaces the old "paste CBOR into Eternl" flow. The pipeline is:
#   1. (one-time) export the Ledger's verification key + hardware-signing file   [keygen]
#   2. produce a witness for the unsigned TX, confirming on the device           [cardano-hw-cli]
#   3. inject the witness, verify the signature locally, and broadcast via Koios  [the jar]
#
# IMPORTANT: step 2 needs a *working* cardano-hw-cli + the Ledger plugged in. On a managed/locked-down
# Mac the unsigned cardano-hw-cli binary may be killed by Gatekeeper (exit 137 / "app can't be opened").
# If so, run THIS script on a personal machine: copy tx.unsigned over, sign, and it submits from there.
# Only tx.unsigned (public) and the witness leave/enter — no keys ever touch the network.
#
# Usage:
#   ./sign-and-submit.sh keygen                 # run once; exports payment.vkey + payment.hwsfile
#   ./sign-and-submit.sh sign                   # witness tx.unsigned -> payment.witness (no submit)
#   ./sign-and-submit.sh sign-submit            # witness + assemble + verify + submit via Koios
#   ./sign-and-submit.sh submit                 # assemble payment.witness + submit (skip witnessing)
#
# Override defaults with env vars, e.g.:
#   HWCLI=/path/to/cardano-hw-cli DERIVATION_PATH=1852H/1815H/0H/0/0 TX_FILE=tx.unsigned ./sign-and-submit.sh sign-submit

set -euo pipefail

# ----- config (override via env) -----
HWCLI="${HWCLI:-/Users/alessio.difazio/Projects/personal/cardano/cardano-hw-cli/cardano-hw-cli}"
DERIVATION_PATH="${DERIVATION_PATH:-1852H/1815H/0H/0/0}"
NETWORK="${NETWORK:---mainnet}"     # or: --testnet-magic 1
TX_FILE="${TX_FILE:-tx.unsigned}"
WITNESS_FILE="${WITNESS_FILE:-payment.witness}"
HWSFILE="${HWSFILE:-payment.hwsfile}"
VKEY_FILE="${VKEY_FILE:-payment.vkey}"
JAR="${JAR:-target/dev-patron-payment-full-0.0.1-SNAPSHOT.jar}"

# ----- pick a Java 21 runtime if available -----
if command -v /usr/libexec/java_home >/dev/null 2>&1 && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
  JAVA="$(/usr/libexec/java_home -v 21)/bin/java"
else
  JAVA="java"
fi

die() { echo "ERROR: $*" >&2; exit 1; }

check_hwcli() {
  [[ -x "$HWCLI" ]] || die "cardano-hw-cli not found/executable at: $HWCLI (set HWCLI=...)"
  # A Gatekeeper-killed binary exits 137 (SIGKILL). Detect early with a clear message.
  if ! "$HWCLI" version >/dev/null 2>&1; then
    rc=$?
    if [[ $rc -eq 137 ]]; then
      die "cardano-hw-cli was killed by macOS (exit 137) — it's an unsigned/quarantined binary blocked by Gatekeeper/MDM.
     Run this 'sign' step on a personal machine instead (copy $TX_FILE over, then copy back $WITNESS_FILE),
     or, if your IT policy allows it, clear quarantine:  xattr -d com.apple.quarantine \"$HWCLI\""
    fi
    die "cardano-hw-cli failed to run (exit $rc)."
  fi
}

keygen() {
  check_hwcli
  echo ">> Exporting verification key + hardware-signing file for path $DERIVATION_PATH ..."
  echo ">> Confirm on your Ledger when prompted."
  "$HWCLI" address key-gen \
    --path "$DERIVATION_PATH" \
    --verification-key-file "$VKEY_FILE" \
    --hw-signing-file "$HWSFILE"
  echo ">> Wrote $VKEY_FILE and $HWSFILE"
}

witness() {
  check_hwcli
  [[ -f "$TX_FILE" ]] || die "$TX_FILE not found. Build it first (e.g. ./start.sh <epoch>)."
  [[ -f "$HWSFILE" ]] || die "$HWSFILE not found. Run: ./sign-and-submit.sh keygen"

  local txin="$TX_FILE"
  echo ">> Witnessing $txin with the Ledger (confirm the outputs on the device) ..."
  if ! "$HWCLI" transaction witness \
        --tx-file "$txin" \
        --hw-signing-file "$HWSFILE" \
        --change-output-key-file "$HWSFILE" \
        $NETWORK \
        --out-file "$WITNESS_FILE"; then
    echo ">> Direct witnessing failed; trying 'transaction transform' to canonicalize CBOR ..."
    "$HWCLI" transaction transform --tx-file "$txin" --out-file tx.transformed
    txin="tx.transformed"
    "$HWCLI" transaction witness \
      --tx-file "$txin" \
      --hw-signing-file "$HWSFILE" \
      --change-output-key-file "$HWSFILE" \
      $NETWORK \
      --out-file "$WITNESS_FILE"
  fi
  # Remember which TX bytes were actually signed — the assembler must use the same ones.
  echo "$txin" > .signed-tx-file
  echo ">> Wrote $WITNESS_FILE (signed bytes: $txin)"
}

assemble_submit() {
  [[ -f "$JAR" ]] || die "$JAR not found. Build it: mvn clean package"
  [[ -f "$WITNESS_FILE" ]] || die "$WITNESS_FILE not found. Run the 'sign' step first."
  local txin
  txin="$(cat .signed-tx-file 2>/dev/null || echo "$TX_FILE")"
  [[ -f "$txin" ]] || die "signed TX file '$txin' not found."
  echo ">> Assembling, verifying signature locally, and submitting via Koios ..."
  "$JAVA" -jar "$JAR" --assemble --tx "$txin" --witness "$WITNESS_FILE" --submit
}

cmd="${1:-sign-submit}"
case "$cmd" in
  keygen)       keygen ;;
  sign)         witness ;;
  submit)       assemble_submit ;;
  sign-submit)  witness; assemble_submit ;;
  *) echo "Usage: $0 {keygen|sign|submit|sign-submit}" >&2; exit 1 ;;
esac
