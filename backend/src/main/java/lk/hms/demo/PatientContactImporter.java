package lk.hms.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Gives the demo patients the names, birth dates, phones, NICs and guardian phones in
 * {@code demo/patients_contact.csv}. It rewrites existing rows instead of adding new ones, so every
 * appointment, admission and invoice stays attached. Patients and CSV rows are paired within each
 * gender in birth-date order, so ages stay close and ward genders still match. Runs once with
 * {@code hms.demo.patient-contacts=true} (env HMS_DEMO_PATIENT_CONTACTS=true); a marker stops a rerun.
 */
@Component
@ConditionalOnProperty(name = "hms.demo.patient-contacts", havingValue = "true")
@Order(Ordered.LOWEST_PRECEDENCE)
public class PatientContactImporter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PatientContactImporter.class);
    static final String MARKER = "demo.patient_contacts_at";

    record Row(String first, String last, String gender, LocalDate dob, String phone, String guardian, String nic) { }

    private record Pt(long id, LocalDate dob, LocalDate registered) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PatientContactImporter(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Integer done = jdbc.queryForObject("SELECT COUNT(*) FROM system_settings WHERE setting_key = ?", Integer.class, MARKER);
        if (done != null && done > 0) {
            log.info("Patient contacts already imported; nothing to do.");
            return;
        }
        List<Row> rows = load();
        int updated = tx.execute(s -> {
            int n = pair("MALE", rows) + pair("FEMALE", rows);
            jdbc.update("INSERT INTO system_settings (setting_key, setting_value, value_type, description) VALUES (?, ?, 'STRING', ?)",
                    MARKER, Instant.now().toString(), "Demo patients took the names and contacts in patients_contact.csv");
            return n;
        });
        log.info("Patient contacts imported onto {} demo patient(s).", updated);
    }

    private int pair(String gender, List<Row> rows) {
        List<Row> mine = rows.stream().filter(r -> r.gender().equals(gender)).sorted(Comparator.comparing(Row::dob)).toList();
        List<Pt> pts = jdbc.query("SELECT id, date_of_birth, DATE(created_at) FROM patients WHERE gender = ? ORDER BY date_of_birth, id",
                (rs, i) -> new Pt(rs.getLong(1), rs.getObject(2, LocalDate.class), rs.getObject(3, LocalDate.class)), gender);
        int n = Math.min(mine.size(), pts.size());
        for (int i = 0; i < n; i++) {
            Row r = mine.get(i);
            Pt p = pts.get(i);
            // a birth date after registration would make no sense; keep the old one there
            LocalDate dob = r.dob().isAfter(p.registered()) ? p.dob() : r.dob();
            jdbc.update("UPDATE patients SET first_name = ?, last_name = ?, nic = ?, date_of_birth = ?, phone = ?, blood_group = NULL, marital_status = NULL, city = NULL, district = NULL WHERE id = ?",
                    r.first(), r.last(), r.nic(), dob, r.phone() != null ? r.phone() : r.guardian(), p.id());
            if (r.guardian() != null) {
                jdbc.update("DELETE FROM patient_emergency_contacts WHERE patient_id = ? AND is_primary", p.id());
                jdbc.update("INSERT INTO patient_emergency_contacts (patient_id, name, relationship, phone, is_primary) VALUES (?, ?, 'Guardian', ?, TRUE)",
                        p.id(), "Guardian", r.guardian());
            }
        }
        return n;
    }

    static List<Row> load() {
        try {
            return parse(new String(new ClassPathResource("demo/patients_contact.csv").getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().toList());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** CSV columns: Name, Age / sex, Date of birth, Phone, Guardian phone, NIC (blank for children). */
    static List<Row> parse(List<String> lines) {
        List<Row> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] c = line.split(",", -1);
            String name = c[0].trim();
            int sp = name.indexOf(' ');
            String gender = c[1].trim().endsWith("F") ? "FEMALE" : "MALE";
            rows.add(new Row(name.substring(0, sp), name.substring(sp + 1), gender, LocalDate.parse(c[2].trim()),
                    digits(c[3]), digits(c[4]), c[5].isBlank() ? null : c[5].trim()));
        }
        return rows;
    }

    private static String digits(String phone) {
        String d = phone.replace(" ", "").trim();
        return d.isEmpty() ? null : d;
    }
}
