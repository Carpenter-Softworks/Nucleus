package de.vptr.nucleus.app.ui;

import java.util.List;
import java.util.regex.Pattern;

/** Reads the tables of a page of the web UI. */
public final class HtmlTables {

    private static final Pattern ROW = Pattern.compile("<tr>(.*?)</tr>", Pattern.DOTALL);
    private static final Pattern CELL = Pattern.compile("<t[hd][^>]*>(.*?)</t[hd]>");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");

    private HtmlTables() {
    }

    /** The cells of every row of every table, as they are escaped, without the tags of a link. */
    public static List<List<String>> rows(final String page) {
        return ROW.matcher(page).results().map(row -> CELL.matcher(row.group(1)).results()
                .map(cell -> TAG.matcher(cell.group(1)).replaceAll("")).toList()).toList();
    }
}
