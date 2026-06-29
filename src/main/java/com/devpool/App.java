package com.devpool;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.koios.KoiosBackendService;
import com.bloxbean.cardano.client.cip.cip20.MessageMetadata;
import com.bloxbean.cardano.client.config.Configuration;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.VkeyWitness;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.util.HexUtil;
import com.devpool.service.CsvReaderService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.HelpFormatter;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.bloxbean.cardano.client.backend.koios.Constants.KOIOS_MAINNET_URL;

/**
 * Main class.
 *
 * <p>Three modes:
 * <ul>
 *   <li><b>build</b> (default, needs {@code -c}): builds the unsigned payout TX and writes it as a
 *       Cardano text-envelope JSON file ({@code -o}, default {@code tx.unsigned}) ready to be signed
 *       by a hardware wallet via {@code cardano-hw-cli}. The CBOR hex is also printed.</li>
 *   <li><b>assemble</b> ({@code --assemble --tx &lt;unsigned&gt; --witness &lt;file&gt;...}): injects the
 *       Ledger witness(es) produced by {@code cardano-hw-cli} into the unsigned TX, verifies every
 *       signature against the TX body hash, then either submits via Koios ({@code --submit}) or writes
 *       the signed TX file ({@code -o}, default {@code tx.signed}).</li>
 *   <li><b>submit</b> ({@code --submit-tx &lt;signed&gt;}): broadcasts an already-signed TX (envelope JSON
 *       or raw hex) through Koios. Escape hatch for txs assembled with {@code cardano-cli}.</li>
 * </ul>
 */
@Slf4j
public class App {
    private static final String HW_ADDR = "addr1qxthrv5gw2mme5fdwwz7az5er8f2s8k7rmyf7z8u9v353fhenvmnavwv0xtlw7998wfk944qq6r6lhq75y03p0myzhmsv39e4u";
    private static final String APP_NAME = "DEV Patron Payment";
    private static final Options OPTIONS = new Options();
    private static final HelpFormatter FORMATTER = new HelpFormatter();

    /** Cardano text-envelope type for a full, not-yet-witnessed transaction (Conway era). */
    private static final String ENVELOPE_TYPE_UNSIGNED = "Unwitnessed Tx ConwayEra";
    /** Cardano text-envelope type for a fully signed transaction (Conway era). */
    private static final String ENVELOPE_TYPE_SIGNED = "Witnessed Tx ConwayEra";
    private static final Pattern CBOR_HEX_PATTERN = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

    static {
        OPTIONS.addOption("h", "help", false, "Show help");
        OPTIONS.addOption("c", "csv", true, "Patrons CSV file (build mode)");
        OPTIONS.addOption("a", "addr", true, "Payment Address addr1... (build mode)");
        OPTIONS.addOption("m", "message", true, "TX Metadata Message (build mode)");
        OPTIONS.addOption("o", "out", true, "Output file (build: unsigned TX, default tx.unsigned; assemble: signed TX, default tx.signed)");
        OPTIONS.addOption(null, "assemble", false, "Assemble mode: inject hardware-wallet witness(es) into an unsigned TX");
        OPTIONS.addOption(null, "tx", true, "Unsigned TX file to assemble (assemble mode)");
        OPTIONS.addOption(null, "witness", true, "Witness file from cardano-hw-cli (assemble mode, repeatable)");
        OPTIONS.addOption(null, "submit", false, "After assembling, submit the signed TX via Koios");
        OPTIONS.addOption(null, "submit-tx", true, "Submit an already-signed TX (envelope JSON or raw hex) via Koios");
    }

    public static void showHelpAndExit() {
        FORMATTER.printHelp(APP_NAME, OPTIONS);
        System.exit(1);
    }

    public void start(String[] args) throws Exception {
        org.apache.commons.cli.CommandLine cmd;
        try {
            cmd = new DefaultParser().parse(OPTIONS, args);
        } catch (ParseException e) {
            log.error("Error: {}", e.getMessage());
            showHelpAndExit();
            return;
        }

        if (cmd.hasOption("h")) {
            showHelpAndExit();
        }

        if (cmd.hasOption("submit-tx")) {
            submitSignedTxFile(cmd.getOptionValue("submit-tx").trim());
        } else if (cmd.hasOption("assemble")) {
            assemble(cmd);
        } else {
            build(cmd);
        }
    }

    /** Build the unsigned payout TX from the CSV and write it as a text-envelope file. */
    private void build(org.apache.commons.cli.CommandLine cmd) throws Exception {
        String csvFileArg = cmd.getOptionValue("c");
        String addrArg = cmd.getOptionValue("a");
        String messageArg = cmd.getOptionValue("m");
        String outArg = cmd.getOptionValue("o", "tx.unsigned");

        if (csvFileArg == null) {
            log.error("CSV file not provided");
            showHelpAndExit();
        }

        var csvService = new CsvReaderService();
        var patrons = csvService.readCsvFile(csvFileArg.trim());
        var hwAddr = new Address(HW_ADDR);
        if (addrArg != null) {
            log.info("Using payment address from args {}", addrArg.trim());
            hwAddr = new Address(addrArg.trim());
        }

        var tx = new Tx().from(hwAddr.getAddress())
                .withChangeAddress(hwAddr.getAddress());

        if (messageArg != null) {
            tx.attachMetadata(MessageMetadata.create().add(messageArg.trim()));
        }

        patrons.forEach(p -> tx.payToAddress(p.address(), Amount.ada(p.ada())));

        var backendService = backend();
        var lastBlock = backendService.getBlockService().getLatestBlock().getValue();
        log.debug("last block height: {}", lastBlock);

        var txOutput = new QuickTxBuilder(backendService).compose(tx)
                .feePayer(hwAddr.getAddress())
                .validTo(lastBlock.getSlot() + (60 * 60)) // 1H TTL
                .build().serializeToHex();

        writeEnvelope(Path.of(outArg), ENVELOPE_TYPE_UNSIGNED, txOutput);
        log.info("Unsigned TX written to {} (sign it with cardano-hw-cli).", outArg);
        log.info("TX CBOR hex:\n{}", txOutput);
    }

    /** Inject hardware-wallet witness(es) into the unsigned TX, verify, then submit or write. */
    private void assemble(org.apache.commons.cli.CommandLine cmd) throws Exception {
        String txFile = cmd.getOptionValue("tx");
        String[] witnessFiles = cmd.getOptionValues("witness");
        if (txFile == null || witnessFiles == null || witnessFiles.length == 0) {
            log.error("--assemble requires --tx <unsigned> and at least one --witness <file>");
            showHelpAndExit();
            return;
        }

        // Deserialize the EXACT bytes that cardano-hw-cli signed (whether transformed or not).
        var txCborHex = readCborHex(Path.of(txFile.trim()));
        var transaction = Transaction.deserialize(HexUtil.decodeHexString(txCborHex));

        var witnessSet = transaction.getWitnessSet();
        if (witnessSet == null) {
            witnessSet = new TransactionWitnessSet();
            transaction.setWitnessSet(witnessSet);
        }
        List<VkeyWitness> vkeyWitnesses = witnessSet.getVkeyWitnesses();
        if (vkeyWitnesses == null) {
            vkeyWitnesses = new ArrayList<>();
            witnessSet.setVkeyWitnesses(vkeyWitnesses);
        }

        for (String wf : witnessFiles) {
            var w = parseVkeyWitness(readCborHex(Path.of(wf.trim())));
            vkeyWitnesses.add(w);
            log.info("Added witness from {} (vkey {}...)", wf, HexUtil.encodeHexString(w.getVkey()).substring(0, 16));
        }

        verifyOrThrow(transaction);

        var signedBytes = transaction.serialize();
        var signedHex = HexUtil.encodeHexString(signedBytes);
        log.info("Assembled & verified TX hash: {}", TransactionUtil.getTxHash(transaction));

        if (cmd.hasOption("submit")) {
            submit(signedBytes);
        } else {
            String outArg = cmd.getOptionValue("o", "tx.signed");
            writeEnvelope(Path.of(outArg), ENVELOPE_TYPE_SIGNED, signedHex);
            log.info("Signed TX written to {}. Re-run with --submit-tx {} to broadcast.", outArg, outArg);
        }
    }

    /**
     * Verify every vkey witness against the TX body hash, and check the metadata (auxiliary data)
     * hash still matches the body. A failure here means the bytes we are about to submit are NOT
     * what the Ledger signed (CBOR canonicalization drift) — abort before broadcasting.
     */
    private void verifyOrThrow(Transaction transaction) throws Exception {
        var txHashHex = TransactionUtil.getTxHash(transaction);
        var message = HexUtil.decodeHexString(txHashHex);
        var signingProvider = Configuration.INSTANCE.getSigningProvider();

        var vkeyWitnesses = transaction.getWitnessSet().getVkeyWitnesses();
        for (int i = 0; i < vkeyWitnesses.size(); i++) {
            var w = vkeyWitnesses.get(i);
            boolean ok = signingProvider.verify(w.getSignature(), message, w.getVkey());
            if (!ok) {
                throw new IllegalStateException(
                        "Witness #" + i + " does NOT verify against the TX body hash " + txHashHex + ".\n" +
                        "The TX bytes differ from what the Ledger signed (CBOR canonicalization mismatch).\n" +
                        "Fall back to: cardano-cli transaction assemble, then submit with --submit-tx.");
            }
            log.info("Witness #{} verified against body hash {}.", i, txHashHex);
        }

        // Metadata integrity: body carries only the aux_data_hash, so a witness can verify while the
        // node still rejects on an aux-hash mismatch. Catch it here.
        var aux = transaction.getAuxiliaryData();
        var bodyAuxHash = transaction.getBody().getAuxiliaryDataHash();
        if (aux != null && bodyAuxHash != null) {
            var actual = aux.getAuxiliaryDataHash();
            if (!Arrays.equals(actual, bodyAuxHash)) {
                throw new IllegalStateException(
                        "Auxiliary (metadata) hash mismatch: body expects " + HexUtil.encodeHexString(bodyAuxHash) +
                        " but assembled metadata hashes to " + HexUtil.encodeHexString(actual) +
                        ". The node would reject this TX. Fall back to cardano-cli assemble.");
            }
            log.info("Metadata (auxiliary data) hash matches the TX body.");
        }
    }

    /** Read a signed TX file (envelope JSON or raw hex) and submit it via Koios. */
    private void submitSignedTxFile(String path) throws Exception {
        var hex = readCborHex(Path.of(path));
        submit(HexUtil.decodeHexString(hex));
    }

    private void submit(byte[] signedTxBytes) throws Exception {
        log.info("Submitting TX ({} bytes) via Koios...", signedTxBytes.length);
        Result<String> result = backend().getTransactionService().submitTransaction(signedTxBytes);
        if (result.isSuccessful()) {
            log.info("Submitted. TX hash: {}", result.getValue());
        } else {
            log.error("Submission FAILED (code {}): {}", result.code(), result.getResponse());
            System.exit(2);
        }
    }

    private BackendService backend() {
        return new KoiosBackendService(KOIOS_MAINNET_URL);
    }

    // ----- text-envelope / CBOR helpers -----

    private void writeEnvelope(Path path, String type, String cborHex) throws Exception {
        String json = "{\n" +
                "    \"type\": \"" + type + "\",\n" +
                "    \"description\": \"\",\n" +
                "    \"cborHex\": \"" + cborHex + "\"\n" +
                "}\n";
        Files.writeString(path, json, StandardCharsets.UTF_8);
    }

    /**
     * Return the CBOR hex from a file that is either a Cardano text-envelope JSON (with a
     * {@code "cborHex"} field) or a raw hex dump.
     */
    private String readCborHex(Path path) throws Exception {
        var content = Files.readString(path, StandardCharsets.UTF_8).trim();
        if (content.startsWith("{")) {
            Matcher m = CBOR_HEX_PATTERN.matcher(content);
            if (!m.find()) {
                throw new IllegalArgumentException("No cborHex field found in envelope file " + path);
            }
            return m.group(1);
        }
        // raw hex: strip any whitespace
        return content.replaceAll("\\s", "");
    }

    /**
     * Parse a {@code cardano-hw-cli} witness file's CBOR into a {@link VkeyWitness}. Accepts either
     * a bare {@code [vkey, signature]} array or the cardano-cli style {@code [0, [vkey, signature]]}
     * type-tagged wrapper.
     */
    private VkeyWitness parseVkeyWitness(String cborHex) throws Exception {
        List<DataItem> items = CborDecoder.decode(HexUtil.decodeHexString(cborHex));
        DataItem root = items.get(0);
        if (!(root instanceof Array rootArr)) {
            throw new IllegalArgumentException("Unexpected witness CBOR (not an array): " + cborHex);
        }
        List<DataItem> elems = rootArr.getDataItems();
        if (elems.size() == 2 && elems.get(0) instanceof ByteString) {
            // [vkey, signature]
            return VkeyWitness.deserialize(rootArr);
        }
        if (elems.size() == 2 && elems.get(1) instanceof Array inner) {
            // [witnessType, [vkey, signature]]
            return VkeyWitness.deserialize(inner);
        }
        throw new IllegalArgumentException("Unrecognized witness CBOR structure: " + cborHex);
    }

    public static void main(String[] args) throws Exception {
        log.info("Starting...");
        new App().start(args);
    }
}
