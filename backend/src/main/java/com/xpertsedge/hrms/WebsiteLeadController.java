package com.xpertsedge.hrms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Accepts signed Registration/Demo leads from the XpertsEdge website backend. */
@RestController
@RequestMapping("/api/integrations")
public class WebsiteLeadController {
  private final ObjectMapper json;
  private final MailboxRepo mailboxes;
  private final WebmailMessageRepo messages;
  private final String signingSecret;
  private final String mailboxAddress;
  private final String mailDomain;

  public WebsiteLeadController(
      ObjectMapper json,
      MailboxRepo mailboxes,
      WebmailMessageRepo messages,
      @Value("${WEBSITE_LEADS_SIGNING_SECRET:}") String signingSecret,
      @Value("${WEBSITE_LEADS_MAILBOX:hr}") String mailboxAddress,
      @Value("${hrms.mail.domain:xpertsedgetech.com}") String mailDomain) {
    this.json = json;
    this.mailboxes = mailboxes;
    this.messages = messages;
    this.signingSecret = signingSecret == null ? "" : signingSecret.trim();
    this.mailboxAddress = mailboxAddress == null ? "hr" : mailboxAddress.trim().toLowerCase(Locale.ROOT);
    this.mailDomain = mailDomain == null ? "xpertsedgetech.com" : mailDomain.trim().toLowerCase(Locale.ROOT);
  }

  private static ResponseStatusException bad() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid website lead payload.");
  }

  private static String field(JsonNode payload, String name, int maximum, boolean required) {
    String value = payload.path(name).isTextual() ? payload.path(name).asText().trim() : "";
    if (value.length() > maximum || (required && value.isBlank())) throw bad();
    return value.replace("\r", "").replace("\u0000", "");
  }

  private static String hmac(String secret, long timestamp, byte[] body) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(mac.doFinal(body));
    } catch (Exception error) {
      throw new IllegalStateException("Website lead signature configuration failed.");
    }
  }

  private boolean signatureIsValid(byte[] body, String timestamp, String signature) {
    if (signingSecret.isBlank() || timestamp == null || signature == null
        || !signature.matches("[a-fA-F0-9]{64}")) return false;
    try {
      long seconds = Long.parseLong(timestamp);
      if (Math.abs(Instant.now().getEpochSecond() - seconds) > 300) return false;
      byte[] expected = hmac(signingSecret, seconds, body).getBytes(StandardCharsets.US_ASCII);
      byte[] supplied = signature.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
      return MessageDigest.isEqual(expected, supplied);
    } catch (NumberFormatException error) {
      return false;
    }
  }

  @PostMapping(value = "/website-leads", consumes = "application/json")
  @Transactional
  public ResponseEntity<Map<String, Object>> receive(
      @RequestBody byte[] body,
      @RequestHeader(value = "X-XE-Timestamp", required = false) String timestamp,
      @RequestHeader(value = "X-XE-Signature", required = false) String signature) {
    if (!signatureIsValid(body, timestamp, signature)) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid website lead signature.");
    }

    try {
      JsonNode payload = json.readTree(body);
      String leadId = field(payload, "leadId", 100, true);
      String name = field(payload, "name", 200, true);
      String email = field(payload, "email", 254, true).toLowerCase(Locale.ROOT);
      String phone = field(payload, "phone", 64, false);
      String course = field(payload, "course", 200, false);
      String formType = field(payload, "formType", 40, true);
      String message = field(payload, "message", 6000, false);
      String landingPage = field(payload, "landingPage", 1000, false);

      if (!leadId.matches("[A-Za-z0-9_-]{10,100}")
          || !email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
          || !formType.matches("[A-Za-z0-9_-]{1,40}")) throw bad();

      String sourceKey = "website-lead:" + leadId;
      if (messages.existsBySourceKey(sourceKey)) {
        return ResponseEntity.ok(Map.of("ok", true, "duplicate", true));
      }

      Mailbox mailbox = mailboxes.findByAddress(mailboxAddress)
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.SERVICE_UNAVAILABLE, "Website enquiry mailbox is not configured."));
      if (!mailbox.active) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Website enquiry mailbox is suspended.");
      }

      WebmailMessage mail = new WebmailMessage();
      mail.id = UUID.randomUUID().toString();
      mail.ownerId = mailbox.id;
      mail.sourceKey = sourceKey;
      mail.fromAddress = email;
      mail.replyToAddress = email;
      mail.toAddress = mailbox.address + "@" + mailDomain;
      mail.subject = "[Website " + formType + "] " + name;
      mail.body = "New website enquiry\n\n"
          + "Name: " + name + "\n"
          + "Email: " + email + "\n"
          + (phone.isBlank() ? "" : "Phone: " + phone + "\n")
          + (course.isBlank() ? "" : "Course: " + course + "\n")
          + "Form: " + formType + "\n"
          + (landingPage.isBlank() ? "" : "Page: " + landingPage + "\n")
          + (message.isBlank() ? "" : "\nMessage:\n" + message);
      mail.folder = "Inbox";
      mail.originalFolder = "Inbox";
      mail.deliveryStatus = "RECEIVED_WEBSITE";
      mail.seen = false;
      messages.save(mail);
      return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("ok", true, "duplicate", false));
    } catch (ResponseStatusException error) {
      throw error;
    } catch (Exception error) {
      throw bad();
    }
  }
}
