package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PostgresTableDigestPostgresIntegrationTest {
    @Test
    void computesStableAndContentSensitiveDigestAgainstRealPostgres() throws Exception {
        String url = System.getenv("DUNO_TEST_POSTGRES_URL");
        String user = System.getenv("DUNO_TEST_POSTGRES_USER");
        String password = System.getenv("DUNO_TEST_POSTGRES_PASSWORD");
        assumeTrue(url != null && !url.isBlank(), "Real PostgreSQL integration is enabled in CI only");

        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS public.duno_digest_ci_probe");
            statement.execute("""
                    CREATE TABLE public.duno_digest_ci_probe (
                        id BIGINT PRIMARY KEY,
                        payload TEXT NOT NULL
                    )
                    """);
            try {
                statement.execute("""
                        INSERT INTO public.duno_digest_ci_probe (id, payload)
                        VALUES (2, 'beta'), (1, 'alpha')
                        """);
                connection.setAutoCommit(false);
                PostgresTableDigestService service = new PostgresTableDigestService();
                service.normalizeSession(connection);
                var initial = service.digest(connection, "duno_digest_ci_probe");
                assertEquals(2L, initial.rowCount());

                statement.executeUpdate("DELETE FROM public.duno_digest_ci_probe");
                statement.executeUpdate("""
                        INSERT INTO public.duno_digest_ci_probe (id, payload)
                        VALUES (1, 'alpha'), (2, 'beta')
                        """);
                var reordered = service.digest(connection, "duno_digest_ci_probe");
                assertEquals(initial.sha256(), reordered.sha256(),
                        "Insertion order must not change a primary-key ordered digest");

                statement.executeUpdate("""
                        UPDATE public.duno_digest_ci_probe SET payload = 'changed' WHERE id = 2
                        """);
                var changed = service.digest(connection, "duno_digest_ci_probe");
                assertNotEquals(initial.sha256(), changed.sha256(),
                        "A changed row value must change the table digest");
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
                statement.execute("DROP TABLE IF EXISTS public.duno_digest_ci_probe");
            }
        }
    }
}
