package com.bnpl.bki.service;

import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.dto.CustomerPiiResponse;
import com.bnpl.common.crypto.HmacUtils;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

@Component
public class GostXmlExportBuilder {

    private final BkiProperties properties;
    private final Clock clock;

    public GostXmlExportBuilder(BkiProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Generates a 218-FZ XML submission payload wrapped with a mocked GOST R 34.10-2012 signature.
     */
    public String buildSignedXmlPackage(BkiExportQueueEntity item, CustomerPiiResponse pii) {
        String body = "<BkiReport218FZ version=\"1.0\">"
                + "<Header>"
                + "<MessageId>" + escapeXml(item.getId().toString()) + "</MessageId>"
                + "<Timestamp>" + escapeXml(Instant.now(clock).toString()) + "</Timestamp>"
                + "<SourceSystem>BNPL-PLATFORM</SourceSystem>"
                + "</Header>"
                + "<Subject>"
                + "<UserId>" + escapeXml(pii.userId().toString()) + "</UserId>"
                + "<FullName>" + escapeXml(pii.fullName()) + "</FullName>"
                + "<Passport>" + escapeXml(pii.passportNumber()) + "</Passport>"
                + "<Snils>" + escapeXml(pii.snils()) + "</Snils>"
                + "<Inn>" + escapeXml(pii.inn() != null ? pii.inn() : "") + "</Inn>"
                + "<BirthDate>" + escapeXml(pii.birthDate() != null ? pii.birthDate().toString() : "") + "</BirthDate>"
                + "</Subject>"
                + "<ContractEvent>"
                + "<ContractId>" + escapeXml(item.getContractId().toString()) + "</ContractId>"
                + "<EventType>" + escapeXml(item.getEventType().name()) + "</EventType>"
                + "<PayloadJson>" + escapeXml(item.getPayload()) + "</PayloadJson>"
                + "</ContractEvent>"
                + "</BkiReport218FZ>";

        String gostMockSignature = HmacUtils.computeHmacHex(body, properties.gostSigningSecret());

        return "<SignedBkiPackage>"
                + body
                + "<GostSignature algorithm=\"GOST-R-34.10-2012-MOCK\">"
                + gostMockSignature
                + "</GostSignature>"
                + "</SignedBkiPackage>";
    }

    /**
     * Builds the signed XML payload, full GOST digest, and redacted diagnostic summary.
     */
    public SignedExportArtifact buildExportArtifact(BkiExportQueueEntity item, CustomerPiiResponse pii) {
        String signedXml = buildSignedXmlPackage(item, pii);
        String gostDigest = HmacUtils.computeHmacHex(signedXml, properties.gostSigningSecret());
        String summary = String.format(
                "218FZ_XML_PACKAGE[queueId=%s, contractId=%s, eventType=%s, phoneMasked=%s, gostDigest=%s]",
                item.getId(), item.getContractId(), item.getEventType(), pii.phoneMasked(), gostDigest.substring(0, 16));
        return new SignedExportArtifact(signedXml, gostDigest, summary);
    }

    /**
     * Redacts raw PII from XML preview strings before logging or returning diagnostics.
     */
    public String buildSafeSummary(BkiExportQueueEntity item, CustomerPiiResponse pii, String signedXml) {
        String signatureHash = HmacUtils.computeHmacHex(signedXml, properties.gostSigningSecret());
        return String.format("218FZ_XML_PACKAGE[queueId=%s, contractId=%s, eventType=%s, phoneMasked=%s, gostDigest=%s]",
                item.getId(), item.getContractId(), item.getEventType(), pii.phoneMasked(), signatureHash.substring(0, 16));
    }

    public record SignedExportArtifact(String signedXml, String gostDigest, String safeSummary) {}

    private static String escapeXml(String input) {
        if (input == null) {
            return "";
        }
        return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
