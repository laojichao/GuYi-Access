package com.guyi.access.config;

import org.hibernate.community.dialect.MySQL57Dialect;
import org.hibernate.dialect.DatabaseVersion;

/**
 * MySQL 5.7 dialect for this deployment.
 *
 * <p>{@link MySQL57Dialect} generates MySQL 5.7-compatible SQL/DDL, but its parent
 * {@code MySQLDialect} still declares 8.0 as the minimum supported version, so Hibernate logs
 * HHH000511 on every startup against a 5.7 server. This subclass only relaxes that version gate;
 * the SQL generation remains the community dialect's 5.7 behaviour.
 */
public class MySQL57LegacyDialect extends MySQL57Dialect {

    @Override
    protected DatabaseVersion getMinimumSupportedVersion() {
        return DatabaseVersion.make(5, 7);
    }
}
