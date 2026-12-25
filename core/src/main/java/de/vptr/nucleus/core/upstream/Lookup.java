package de.vptr.nucleus.core.upstream;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Looks up the addresses of a name, so that tests can supply their own. */
@FunctionalInterface
interface Lookup {

    InetAddress[] lookup(String host) throws UnknownHostException;
}
