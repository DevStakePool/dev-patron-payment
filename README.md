# dev-patron-payment
DEV pool patron epoch payment application

This is a small Java stand-alone application that is used to create a Cardano TX starting from a CSV file with multiple addresses.

See file [patron.csv](patrons.csv)

## Build
The application needs Java 21

```bash
mvn clean package
```

## Run

Execute
```bash
java -jar target/dev-patron-payment-full-0.0.1-SNAPSHOT.jar -h

```

This last command will show the following output

```
usage: DEV Patron Payment
 -a,--addr <arg>      Payment Address addr1...
 -c,--csv <arg>       Patrons CSV file
 -h,--help            Show help
 -m,--message <arg>   TX Metadata Message
```

## Example

```bash
java -jar target/dev-patron-payment-full-0.0.1-SNAPSHOT.jar \
    -c patrons.csv \
    -m "Hello TX"
```

This builds the unsigned transaction and writes it to `tx.unsigned` (a Cardano text-envelope file),
also printing the CBOR hex.

## Signing with a Ledger and submitting via Koios

Eternl removed the "paste an external transaction and sign it" flow, so the tool now signs with a
Ledger directly via [`cardano-hw-cli`](https://github.com/vacuumlabs/cardano-hw-cli) and submits
through Koios — no full node or GUI wallet required.

The application has three modes:

| Mode | Command | What it does |
| --- | --- | --- |
| build (default) | `-c patrons.csv -m "..." [-o tx.unsigned]` | Build the unsigned TX, write a text-envelope file |
| assemble | `--assemble --tx tx.unsigned --witness payment.witness [--submit]` | Inject the Ledger witness, **verify the signature against the TX body hash**, then submit via Koios (`--submit`) or write `tx.signed` |
| submit | `--submit-tx tx.signed` | Broadcast an already-signed TX (envelope or raw hex) via Koios |

The `assemble` step verifies every witness locally before broadcasting: if the bytes differ from what
the Ledger signed (CBOR canonicalization drift) it aborts instead of submitting an invalid TX.

### End-to-end flow

```bash
# 1. Build the unsigned TX
./start.sh <epoch>                  # -> tx.unsigned

# 2. (one-time) export the Ledger's verification key + hardware-signing file
./sign-and-submit.sh keygen

# 3. Sign on the Ledger and submit through Koios
./sign-and-submit.sh sign-submit
```

See [`sign-and-submit.sh`](sign-and-submit.sh) for the individual `keygen` / `sign` / `submit` steps
and the configurable env vars (`HWCLI`, `DERIVATION_PATH`, `NETWORK`, ...).

> **Managed/locked-down Mac?** The `cardano-hw-cli` binary is unsigned and may be killed by macOS
> Gatekeeper (exit 137, "app can't be opened"). The signing step is fully offline, so run it on a
> personal machine: copy `tx.unsigned` over, run `./sign-and-submit.sh sign-submit` there, and only
> the public TX + witness ever move. No private keys touch disk or network.

