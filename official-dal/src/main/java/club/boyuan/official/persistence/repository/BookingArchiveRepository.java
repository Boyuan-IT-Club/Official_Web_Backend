package club.boyuan.official.persistence.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class BookingArchiveRepository {
    private final JdbcTemplate jdbc;

    public void store(String key, String evidence) {
        jdbc.update("CALL delivery_archive_booking(?,?)", key, evidence);
    }
}
