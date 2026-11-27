package com.guyi.access.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;

/**
 * Brings the legacy {@code blacklists} table to the app-scoped schema.
 *
 * <p>Older databases have a UNIQUE index on {@code value} alone. Hibernate's ddl-auto=update adds
 * the new {@code app_id} column and the (app_id, type, value) constraint, but it does not remove the
 * old single-column unique index. Without dropping it, the same device could never be blacklisted
 * separately in two applications. This migration is idempotent and MySQL/MariaDB-only; H2 tests get
 * the new schema from Hibernate directly.
 */
@Component
public class BlacklistSchemaMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BlacklistSchemaMigration.class);

    private final JdbcTemplate jdbcTemplate;

    public BlacklistSchemaMigration(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        DataSource dataSource = jdbcTemplate.getDataSource();
        if (dataSource == null) {
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
            if (!normalized.contains("mysql") && !normalized.contains("mariadb")) {
                return;
            }
        } catch (Exception e) {
            log.warn("Skipping blacklist schema migration: cannot inspect database", e);
            return;
        }

        try {
            // Legacy rows had no scope: they were global. NULL is treated as global by the query,
            // but normalising it keeps the unique key usable.
            jdbcTemplate.update("UPDATE blacklists SET app_id = 0 WHERE app_id IS NULL");

            List<String> legacyIndexes = jdbcTemplate.queryForList(
                    "SELECT INDEX_NAME FROM information_schema.statistics "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'blacklists' "
                            + "AND NON_UNIQUE = 0 "
                            + "GROUP BY INDEX_NAME HAVING COUNT(*) = 1 AND MAX(COLUMN_NAME) = 'value'",
                    String.class);
            for (String index : legacyIndexes) {
                String safeName = index.replace("`", "``");
                jdbcTemplate.execute("ALTER TABLE blacklists DROP INDEX `" + safeName + "`");
                log.info("Dropped legacy unique index {} on blacklists(value)", index);
            }

            Long hasNewIndex = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.statistics "
                            + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'blacklists' "
                            + "AND INDEX_NAME = 'uk_blacklist_app_type_value'",
                    Long.class);
            if (hasNewIndex == null || hasNewIndex == 0) {
                jdbcTemplate.execute("CREATE UNIQUE INDEX uk_blacklist_app_type_value "
                        + "ON blacklists (app_id, type, value)");
                log.info("Created unique index uk_blacklist_app_type_value on blacklists");
            }
        } catch (Exception e) {
            log.error("Blacklist schema migration failed; per-app blacklist isolation may be incomplete", e);
        }
    }
}
