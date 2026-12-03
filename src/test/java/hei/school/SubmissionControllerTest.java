package hei.school;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

class SubmissionControllerTest {

    @Test
    void gradeIsPublishedWhenSmsSendingFails() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SmsSender smsSender = mock(SmsSender.class);
        LocalDateTime deadline = LocalDateTime.of(2026, 12, 1, 23, 59);
        LocalDateTime submittedAt = LocalDateTime.of(2026, 11, 30, 12, 0);

        Map<String, Object> row = new HashMap<>();
        row.put("max_points", new BigDecimal("20.00"));
        row.put("deadline", Timestamp.valueOf(deadline));
        row.put("submitted_at", Timestamp.valueOf(submittedAt));
        row.put("full_name", "Alice Student");
        row.put("email", "alice@example.test");
        row.put("phone", "+261 34 00 000 01");
        row.put("title", "Tri à bulles");
        when(jdbcTemplate.queryForList(anyString(), eq(42L))).thenReturn(List.of(row));
        doThrow(new IllegalStateException("SMS indisponible"))
                .when(smsSender).send(eq("+261 34 00 000 01"), anyString());

        SubmissionController controller = new SubmissionController(jdbcTemplate, mailSender, smsSender);
        ResponseEntity<?> response = controller.grade(42L, Map.of("points", 14.4));

        assertEquals(200, response.getStatusCode().value());
        verify(mailSender).send(any(SimpleMailMessage.class));
        verify(smsSender).send("+261 34 00 000 01",
                "Votre note pour « Tri à bulles » est disponible : 14.4/20.");
        verify(jdbcTemplate).update(
                "UPDATE submission SET raw_points = ?, feedback = ?, graded_at = now() WHERE id = ?",
                new BigDecimal("14.40"), null, 42L);
    }
}
