package de.vptr.nucleus.app;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.InflaterOutputStream;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import javax.xml.stream.XMLInputFactory;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.TokenStreamFactory;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;

import de.vptr.nucleus.app.fixture.ParserFixture;
import de.vptr.nucleus.core.parse.GzipUnpacker;
import de.vptr.nucleus.core.parse.PackagesReader;
import de.vptr.nucleus.core.parse.Parsers;

/**
 * XML, JSON, archives, GZIP and XZ are read only through {@code core}'s {@code parse} package, whose readers have
 * limits. This catches the usual ways around it, not every one: {@code Properties.loadFromXML} or a file system over a
 * ZIP, for example, passes.
 */
class ParserFenceTest {

    private static final DescribedPredicate<JavaClass> READERS_WITHOUT_LIMITS =
            resideInAnyPackage("javax.xml.parsers..", "javax.xml.transform..", "javax.xml.validation..",
                    "javax.xml.xpath..", "org.xml.sax..", "java.util.jar..", "com.fasterxml.jackson.databind..",
                    "jakarta.json..", "io.vertx.core.json..", "io.vertx.core.parsetools..",
                    "org.apache.hc.client5.http.entity..", "org.tukaani.xz..")
                    .or(belongToAnyOf(XMLInputFactory.class, ZipFile.class, ZipInputStream.class, GZIPInputStream.class,
                            Inflater.class, InflaterInputStream.class, InflaterOutputStream.class))
                    .or(assignableTo(TokenStreamFactory.class));

    private static final ArchRule NO_READERS_WITHOUT_LIMITS = noClasses().that()
            .resideOutsideOfPackage("de.vptr.nucleus.core.parse").should().dependOnClassesThat(READERS_WITHOUT_LIMITS)
            .because("content from an upstream is read with the limits of the parse package (ADR-28)");

    @Test
    void productionCodeReadsWithLimits() {
        Fence.assertProductionKeeps(NO_READERS_WITHOUT_LIMITS);
    }

    @Test
    void ruleCatchesReadersWithoutLimits() {
        Fence.assertCatches(NO_READERS_WITHOUT_LIMITS, ParserFixture.class, "documentBuilder", "transformer", "schema",
                "xpath", "saxInput", "xmlInput", "jar", "zipFile", "zipStream", "gzipStream", "inflater",
                "inflaterInput", "inflaterOutput", "xzStream", "unpackedEntity", "jsonFactory", "objectMapper",
                "jakartaJson", "vertxJson", "vertxParser");
    }

    @Test
    void scanReachesTheReadersInCore() {
        Fence.assertScanReaches(READERS_WITHOUT_LIMITS, GzipUnpacker.class, PackagesReader.class, Parsers.class);
    }
}
