package com.xpertsedge.hrms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Receives signed website enquiries. A leadId can create one mailbox message only. */
@RestController
@RequestMapping("/api/integrations")
public class WebsiteLeadController {
  private static final long MAX_SIGNATURE_AGE_SECONDS = 300;
  private final String secret;
  private final String mailboxAddress;
  private final ObjectMapper json;
  private final MailboxRepo boxes;
  private final WebmailMessageRepo messages;

  public WebsiteLeadController(
      @Value("${WEBSITE_LEADS_SIGNING_SECRET:}") String secret,
      @Value("${WEBSITE_LEADS_MAILBOX:hr}") String mailboxAddress,
      ObjectMapper json,
      MailboxRepo boxes,
      WebmailMessageRepo messages) {
    this.secret = secret.trim();
    this.mailboxAddress = mailboxAddress.trim().toLowerCase(Locale.ROOT);
    this.json = json;
    this.boxes = boxes;
    this.messages = messages;
  }

  @PostMapping(value = "/website-leads", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> receive(
      @RequestBody byte[] raw,
      @RequestHeader(value = "X-XE-Timestamp", required = false) String timestamp,
      @RequestHeader(value = "X-XE-Signature", required = false) String signature) {
    verify(raw, timestamp, signature);
    try {
      JsonNode body = json.readTree(raw);
      String leadId = required(body, "leadId", 100);
      String name = required(body, "name", 200);
      String email = optional(body, "email", 254);
      String phone = optional(body, "phone", 64);
      String course = optional(body, "course", 200);
      String formType = optional(body, "formType", 80);
      String message = optional(body, "message", 5000);
      String landingPage = body.path("attribution").path("landing_page").asText("");
      if (landingPage.isBlank()) landingPage = optional(body, "landingPage", 2000);

      String sourceKey = "website-lead:" + leadId;
      if (messages.existsBySourceKey(sourceKey)) {
        return ResponseEntity.ok(Map.of("ok", true, "duplicate", true));
      }

      Mailbox mailbox = boxes.findByAddress(mailboxAddress)
          .filter(box -> box.active)
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Website lead mailbox is unavailable."));
      WebmailMessage entry = new WebmailMessage();
      entry.id = UUID.randomUUID().toString();
      entry.ownerId = mailbox.id;
      entry.sourceKey = sourceKey;
      entry.fromAddress = email.isBlank() ? "website@xpertsedgetech.com" : email;
      entry.toAddress = mailbox.address + "@xpertsedgetech.com";
      entry.subject = "[Website " + (formType.isBlank() ? "enquiry" : formType) + "] " + name;
      entry.body = String.join("\n",
          "New website enquiry", "", "Name: " + name, "Email: " + email, "Phone: " + phone,
          "Course: " + course, "Form: " + formType, "Page: " + landingPage, "", "Message:", message);
      entry.folder = "Inbox";
      entry.originalFolder = "Inbox";
      entry.deliveryStatus = "RECEIVED_WEBSITE";
      entry.tag = "RECEIVED_WEBSITE";
      messages.saveAndFlush(entry);
      return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("ok", true, "duplicate", false));
    } catch (DataIntegrityViolationException duplicate) {
      // source_key has a database UNIQUE constraint: concurrent submissions remain idempotent.
      return ResponseEntity.ok(Map.of("ok", true, "duplicate", true));
    } catch (ResponseStatusException exception) {
      throw exception;
    } catch (Exception exception) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid website lead payload.");
    }
  }

  private void verify(byte[] raw, String timestamp, String signature) {
    if (secret.isBlank() || timestamp == null || signature == null) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing website lead signature.");
    }
    try {
      long sentAt = Long.parseLong(timestamp);
      if (Math.abs(Instant.now().getEpochSecond() - sentAt) > MAX_SIGNATURE_AGE_SECONDS) {
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Expired website lead signature.");
      }
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
      byte[] expected = mac.doFinal(raw);
      if (!MessageDigest.isEqual(expected, hex(signature))) {
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid website lead signature.");
      }
    } catch (NumberFormatException exception) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid website lead timestamp.");
    } catch (ResponseStatusException exception) {
      throw exception;
    } catch (Exception exception) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid website lead signature.");
    }
  }

  private static String required(JsonNode body, String key, int maximum) {
    String value = optional(body, key, maximum);
    if (value.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " is required.");
    return value;
  }

  private static String optional(JsonNode body, String key, int maximum) {
    if (!body.path(key).isTextual()) return "";
    String value = body.path(key).asText().trim();
    if (value.length() > maximum || value.chars().anyMatch(Character::isISOControl)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid " + key + ".");
    }
    return value;
  }

  private static byte[] hex(String value) {
    if (value.length() % 2 != 0) return new byte[0];
    try {
      byte[] out = new byte[value.length() / 2];
      for (int index = 0; index < out.length; index++) out[index] = (byte) Integer.parseInt(value.substring(index * 2, index * 2 + 2), 16);
      return out;
    } catch (RuntimeException exception) {
      return new byte[0];
    }
  }
}
