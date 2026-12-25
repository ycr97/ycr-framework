package com.ycr.framework.data.permission.integration;

import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

final class SqlDialectContainer {

    private SqlDialectContainer() {
    }

    static JdbcDatabaseContainer<?> create() {
        String dialect = requiredEnvironmentVariable("YCR_TEST_DATABASE");
        return switch (dialect) {
            case "mysql" -> new MySQLContainer("mysql:8.4")
                    .withDatabaseName("ycr")
                    .withUsername("ycr")
                    .withPassword("ycr");
            case "postgresql" -> new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("ycr")
                    .withUsername("ycr")
                    .withPassword("ycr");
            default -> throw new IllegalArgumentException(
                    "Unsupported YCR_TEST_DATABASE: " + dialect + "; expected mysql or postgresql");
        };
    }

    static void logDatabaseMetadata(DataSource dataSource, Class<?> testClass) {
        if (dataSource == null) {
            throw new IllegalStateException("DataSource is required to verify active SQL dialect");
        }
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            System.out.printf(
                    "[YCR-DIALECT-EVIDENCE] testClass=%s product=%s version=%s driver=%s jdbcUrl=%s%n",
                    testClass.getName(),
                    metaData.getDatabaseProductName(),
                    metaData.getDatabaseProductVersion(),
                    metaData.getDriverName(),
                    metaData.getURL());
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to inspect JDBC metadata for dialect verification", ex);
        }
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required when dialect integration tests are enabled");
        }
        return value;
    }
}
