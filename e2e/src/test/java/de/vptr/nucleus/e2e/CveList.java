package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;

/**
 * A main class that runs in dependency-check's container, with the database driver that dependency-check comes with: it
 * writes the ID of every CVE in a database to a file, one on each line.
 */
final class CveList {

    private CveList() {
    }

    /** Takes the database's URL, its user and password, and the file to write. */
    public static void main(final String[] arguments) throws IOException, SQLException {
        final var cves = new ArrayList<String>();
        try (var connection = DriverManager.getConnection(arguments[0], arguments[1], arguments[2]);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT cve FROM vulnerability")) {
            while (rows.next()) {
                cves.add(rows.getString(1));
            }
        }
        Files.write(Path.of(arguments[3]), cves);
    }
}
