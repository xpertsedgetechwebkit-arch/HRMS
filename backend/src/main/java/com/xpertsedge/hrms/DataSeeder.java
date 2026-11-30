package com.xpertsedge.hrms;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
@Component
public class DataSeeder implements CommandLineRunner {
  private final MailNamespaceRepo namespace;
  @Value("${hrms.admin.email}") private String email;
  @Value("${hrms.admin.password}") private String password;
  // Deliberately blank by default. This is an explicit local recovery path for
  // a forgotten administrator password; it never runs during an ordinary start.
  @Value("${hrms.admin.reset-password:}") private String resetPassword;
  @Value("${hrms.admin.name:Admin}") private String name;
  @Value("${hrms.auth.production:false}") private boolean production;
  private final UserRepo users; private final BCryptPasswordEncoder enc;
  public DataSeeder(UserRepo u, BCryptPasswordEncoder e, MailNamespaceRepo namespace) { users = u; enc = e; this.namespace=namespace; }
  @Override public void run(String... args) {
    email=email.trim().toLowerCase(Locale.ROOT);
    if(!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+") || name.isBlank()) throw new IllegalStateException("Valid ADMIN_EMAIL and ADMIN_NAME required");
    if(production && (password.length()<12 || password.getBytes(StandardCharsets.UTF_8).length>72 || "Admin@123".equals(password))) throw new IllegalStateException("Production ADMIN_PASSWORD must be 12+ characters, at most 72 bytes, and not the demo password");
    if(production && users.findAll().stream().anyMatch(u -> enc.matches("Admin@123",u.passwordHash))) throw new IllegalStateException("Existing database has a demo-password account. Rotate its password before production deployment.");
    if (users.count() == 0) { AppUser u = new AppUser(); u.email=email; u.name=name; u.passwordHash=enc.encode(password); users.save(u); }
    if (!resetPassword.isBlank()) {
      if (resetPassword.length()<12 || resetPassword.getBytes(StandardCharsets.UTF_8).length>72) throw new IllegalStateException("Administrator reset password must be 12+ characters, at most 72 UTF-8 bytes.");
      AppUser administrator=users.findByEmail(email).orElseThrow(()->new IllegalStateException("Configured administrator account was not found"));
      administrator.passwordHash=enc.encode(resetPassword);
      users.save(administrator);
      org.slf4j.LoggerFactory.getLogger(DataSeeder.class).warn("Administrator password reset via explicit startup setting");
    }
    if(!namespace.existsById(1L)) { MailNamespace n=new MailNamespace(); n.id=1L; namespace.save(n); }
    org.slf4j.LoggerFactory.getLogger(DataSeeder.class).info("Administrator bootstrap verified");
  }
}
