package de.vptr.nucleus.app.ui;

import java.util.Optional;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillLog;
import de.vptr.nucleus.core.access.Refusal;
import de.vptr.nucleus.core.access.UiPass;
import de.vptr.nucleus.core.access.UiRules;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Ui;
import io.vertx.ext.web.RoutingContext;

/** Lets a request see the UI, or answers it with a refusal. */
@Singleton
class UiCheck {

    /** The request header in which the proxy sends the proof. */
    private static final String PROOF = "Nucleus-UI-Proof";

    private final UiRules rules;
    private final FillLog log;
    private final UiResponder responder;

    UiCheck(final NucleusConfig config, final FillLog log, final UiResponder responder) {
        this.rules = new UiRules(config.ui().map(Ui::proofSha256));
        this.log = log;
        this.responder = responder;
    }

    /**
     * The pass for the request, or empty if it is refused: then the response is over when this returns, so it must not
     * run on the event loop. The presented value is neither logged nor sent back.
     */
    Optional<UiPass> check(final RoutingContext context, final HttpHeaders headers, final String address) {
        return switch (this.rules.check(headers.getRequestHeader(PROOF))) {
            case final UiPass pass -> Optional.of(pass);
            case final Refusal refusal -> {
                refusal.reason().ifPresent(reason -> this.log.accessRefused("the UI", address, reason));
                this.responder.text(context, Status.fromStatusCode(refusal.status()),
                        "nucleus got no proof that the proxy asked for a login. See \"The web UI\" in "
                                + "docs/deployment.md.");
                yield Optional.empty();
            }
        };
    }
}
