package hei.school;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SubmissionController {

    private static final Logger logger = LoggerFactory.getLogger(SubmissionController.class);

    private final JdbcTemplate jdbcTemplate;
    private final JavaMailSender mailSender;
    private final SmsSender smsSender;

    public SubmissionController(JdbcTemplate jdbcTemplate, JavaMailSender mailSender, SmsSender smsSender) {
        this.jdbcTemplate = jdbcTemplate;
        this.mailSender = mailSender;
        this.smsSender = smsSender;
    }

    @PostMapping("/exercises/{id}/submissions")
    public ResponseEntity<?> submit(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (body.get("studentId") == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "studentId est obligatoire"));
        }
        long studentId = ((Number) body.get("studentId")).longValue();
        String content = (String) body.get("content");
        String repoUrl = (String) body.get("repoUrl");
        if ((content == null || content.isBlank()) && (repoUrl == null || repoUrl.isBlank())) {
            return ResponseEntity.badRequest().body(Map.of("error", "Il faut du code ou un lien vers un dépôt GitHub"));
        }
        if (repoUrl != null && !repoUrl.isBlank() && !repoUrl.startsWith("https://github.com/")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Le lien doit pointer vers GitHub"));
        }

        List<Map<String, Object>> exercises = jdbcTemplate.queryForList("SELECT * FROM exercise WHERE id = ?", id);
        if (exercises.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Exercice introuvable"));
        }
        List<Map<String, Object>> students = jdbcTemplate.queryForList("SELECT * FROM student WHERE id = ?", studentId);
        if (students.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Étudiant introuvable"));
        }
        Integer already = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM submission WHERE exercise_id = ? AND student_id = ?", Integer.class, id, studentId);
        if (already != null && already > 0) {
            return ResponseEntity.status(409).body(Map.of("error", "Cet étudiant a déjà soumis cet exercice"));
        }

        LocalDateTime deadline = ((Timestamp) exercises.get(0).get("deadline")).toLocalDateTime();
        LocalDateTime now = LocalDateTime.now();
        int lateDays = GradeCalculator.lateDays(deadline, now);
        boolean late = lateDays > 0;

        jdbcTemplate.update(
                "INSERT INTO submission (exercise_id, student_id, content, repo_url, submitted_at) VALUES (?, ?, ?, ?, ?)",
                id, studentId, content, repoUrl, Timestamp.valueOf(now));
        Long submissionId = jdbcTemplate.queryForObject("SELECT max(id) FROM submission", Long.class);

        Map<String, Object> result = new HashMap<>();
        result.put("id", submissionId);
        result.put("submittedAt", now);
        result.put("late", late);
        result.put("lateDays", lateDays);
        result.put("message", late ? "Soumission enregistrée, mais en retard" : "Soumission enregistrée");
        return ResponseEntity.status(201).body(result);
    }

    @GetMapping("/submissions/{id}")
    public ResponseEntity<?> get(@PathVariable long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT s.*, e.title, e.deadline, e.max_points FROM submission s JOIN exercise e ON e.id = s.exercise_id WHERE s.id = ?",
                id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Soumission introuvable"));
        }
        Map<String, Object> row = rows.get(0);
        LocalDateTime deadline = ((Timestamp) row.get("deadline")).toLocalDateTime();
        LocalDateTime submittedAt = ((Timestamp) row.get("submitted_at")).toLocalDateTime();
        GradeCalculator.Result grade = row.get("raw_points") == null ? null
                : GradeCalculator.calculate((BigDecimal) row.get("raw_points"),
                        (BigDecimal) row.get("max_points"), deadline, submittedAt);

        Map<String, Object> result = new HashMap<>();
        result.put("id", row.get("id"));
        result.put("exercise", row.get("title"));
        result.put("studentId", row.get("student_id"));
        result.put("content", row.get("content"));
        result.put("repoUrl", row.get("repo_url"));
        result.put("submittedAt", submittedAt);
        result.put("late", GradeCalculator.lateDays(deadline, submittedAt) > 0);
        if (grade != null) {
            double raw = ((BigDecimal) row.get("raw_points")).doubleValue();
            result.put("rawPoints", raw);
            result.put("rawGrade", grade.rawGrade());
            result.put("grade", grade.grade());
            result.put("lateDays", grade.lateDays());
            result.put("penaltyPercent", grade.penaltyPercent());
            result.put("feedback", row.get("feedback"));
        }
        return ResponseEntity.ok(result);
    }

    @PutMapping("/submissions/{id}/grade")
    public ResponseEntity<?> grade(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (body.get("points") == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "points est obligatoire"));
        }
        if (!(body.get("points") instanceof Number pointValue)) {
            return ResponseEntity.badRequest().body(Map.of("error", "points doit être un nombre"));
        }
        BigDecimal requestedPoints = new BigDecimal(pointValue.toString());
        String feedback = (String) body.get("feedback");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT s.*, e.title, e.deadline, e.max_points, st.full_name, st.email, st.phone "
                        + "FROM submission s JOIN exercise e ON e.id = s.exercise_id JOIN student st ON st.id = s.student_id "
                        + "WHERE s.id = ?",
                id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Soumission introuvable"));
        }
        Map<String, Object> row = rows.get(0);
        BigDecimal maxPoints = (BigDecimal) row.get("max_points");
        if (requestedPoints.signum() < 0 || requestedPoints.compareTo(maxPoints) > 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "Les points doivent être entre 0 et " + maxPoints));
        }
        BigDecimal points = requestedPoints.setScale(2, RoundingMode.HALF_UP);

        jdbcTemplate.update("UPDATE submission SET raw_points = ?, feedback = ?, graded_at = now() WHERE id = ?",
                points, feedback, id);

        LocalDateTime deadline = ((Timestamp) row.get("deadline")).toLocalDateTime();
        LocalDateTime submittedAt = ((Timestamp) row.get("submitted_at")).toLocalDateTime();
        GradeCalculator.Result calculatedGrade = GradeCalculator.calculate(points, maxPoints, deadline, submittedAt);
        boolean late = calculatedGrade.lateDays() > 0;

        // notify the student by email
        String fullName = (String) row.get("full_name");
        String firstName = fullName.split(" ")[0];
        String title = (String) row.get("title");
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom("notes@kilasy.test");
        message.setTo((String) row.get("email"));
        message.setSubject("Kilasy : nouvelle note pour " + title);
        String text = "Bonjour " + firstName + ",\n\n"
                + "Ta note pour « " + title + " » est disponible : " + calculatedGrade.grade() + "/20.\n";
        if (calculatedGrade.penaltyPercent() > 0) {
            text += "Note brute : " + calculatedGrade.rawGrade() + "/20 ; pénalité de retard : "
                    + calculatedGrade.penaltyPercent() + " %.\n";
        }
        if (feedback != null && !feedback.isBlank()) {
            text += "\nCommentaire de l'enseignant : " + feedback + "\n";
        }
        text += "\nL'équipe Kilasy";
        message.setText(text);
        mailSender.send(message);
        System.out.println("Email de note envoyé à " + row.get("email"));

        String phoneNumber = (String) row.get("phone");
        if (phoneNumber != null && !phoneNumber.isBlank()) {
            String sms = "Votre note pour « " + title + " » est disponible : " + calculatedGrade.grade() + "/20.";
            try {
                smsSender.send(phoneNumber, sms);
            } catch (RuntimeException exception) {
                logger.error("Échec de l'envoi du SMS de note à {}", phoneNumber, exception);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("id", id);
        result.put("rawPoints", points);
        result.put("maxPoints", maxPoints);
        result.put("rawGrade", calculatedGrade.rawGrade());
        result.put("grade", calculatedGrade.grade());
        result.put("late", late);
        result.put("lateDays", calculatedGrade.lateDays());
        result.put("penaltyPercent", calculatedGrade.penaltyPercent());
        result.put("feedback", feedback);
        return ResponseEntity.ok(result);
    }
}
