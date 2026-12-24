package org.relaychat.agent.cloud;

import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The site of a page: what a route, the lease and the import filter key on (docs relay-cloud-wire.md: the registrable
 * domain, eTLD+1, lower case). Android has no public suffix API the core can use, so the common multi-label suffixes
 * are listed (the same list as iOS {@code CloudSite}); a suffix missing from the list makes a site one label too wide,
 * which only makes the hold coarser, never lets two holders in.
 *
 * <p>The lab's rules (the wire): a plain IP host is its own site; {@code *.sslip.io} and {@code *.nip.io} hosts of an
 * IP are the IP with the suffix ({@code lab.127.0.0.1.sslip.io} → {@code 127.0.0.1.sslip.io}); {@code localtest.me} is a
 * suffix ({@code a.lab.localtest.me} → {@code lab.localtest.me}).
 */
public final class CloudSite {
    private CloudSite() {
    }

    static final Set<String> MULTI_LABEL_SUFFIXES = new HashSet<String>(Arrays.asList(
            // ICANN second levels
            "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk", "net.uk", "sch.uk", "nhs.uk",
            "com.au", "net.au", "org.au", "edu.au", "gov.au", "asn.au", "id.au",
            "co.nz", "net.nz", "org.nz", "govt.nz", "ac.nz",
            "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp", "gr.jp", "ad.jp", "ed.jp", "lg.jp",
            "co.kr", "or.kr", "ne.kr", "go.kr", "ac.kr", "re.kr",
            "com.br", "net.br", "org.br", "gov.br", "edu.br",
            "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
            "com.hk", "net.hk", "org.hk", "edu.hk", "gov.hk",
            "com.tw", "net.tw", "org.tw", "edu.tw", "gov.tw",
            "com.sg", "net.sg", "org.sg", "edu.sg", "gov.sg",
            "co.in", "net.in", "org.in", "gov.in", "ac.in", "firm.in", "gen.in", "ind.in",
            "com.mx", "net.mx", "org.mx", "gob.mx", "edu.mx",
            "com.ar", "net.ar", "org.ar", "gob.ar",
            "com.tr", "net.tr", "org.tr", "gov.tr", "edu.tr",
            "co.za", "org.za", "net.za", "gov.za", "ac.za",
            "co.il", "org.il", "net.il", "ac.il", "gov.il",
            "com.ua", "net.ua", "org.ua", "kiev.ua", "in.ua",
            "com.ru", "net.ru", "org.ru", "spb.ru", "msk.ru",
            "co.id", "or.id", "ac.id", "go.id", "web.id",
            "com.my", "net.my", "org.my", "gov.my", "edu.my",
            "com.ph", "net.ph", "org.ph", "gov.ph", "edu.ph",
            "com.vn", "net.vn", "org.vn", "gov.vn", "edu.vn",
            "co.th", "in.th", "or.th", "ac.th", "go.th",
            "com.pl", "net.pl", "org.pl", "gov.pl", "edu.pl",
            "com.es", "org.es", "nom.es", "gob.es", "edu.es",
            "com.pt", "org.pt", "gov.pt", "edu.pt",
            "com.co", "net.co", "org.co", "gov.co", "edu.co",
            "com.pe", "net.pe", "org.pe", "gob.pe",
            "com.eg", "net.eg", "org.eg", "gov.eg", "edu.eg",
            "com.sa", "net.sa", "org.sa", "gov.sa", "edu.sa",
            "com.pk", "net.pk", "org.pk", "gov.pk", "edu.pk",
            "co.ke", "or.ke", "ne.ke", "go.ke", "ac.ke",
            "com.ng", "net.ng", "org.ng", "gov.ng", "edu.ng",
            // Private suffixes: hosting where each subdomain is someone else's site.
            "github.io", "githubusercontent.com", "gitlab.io", "herokuapp.com", "vercel.app", "netlify.app",
            "pages.dev", "workers.dev", "web.app", "firebaseapp.com", "appspot.com", "blogspot.com",
            "azurewebsites.net", "cloudfront.net", "s3.amazonaws.com", "elasticbeanstalk.com", "fly.dev",
            "onrender.com", "ngrok.io", "ngrok-free.app", "ngrok.app", "glitch.me", "repl.co", "replit.app",
            "surge.sh", "now.sh", "fastly.net", "myshopify.com", "wordpress.com", "tumblr.com", "wixsite.com"));

    /** The site of a host (lower case, no trailing dot, IPv6 without brackets). */
    public static String siteOfHost(String rawHost) {
        if (rawHost == null) return "";
        String host = rawHost.toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.isEmpty() || host.contains(":") || isIPv4(host)) return host;
        // The plugin's rules (siteOfHost in cloud.go): localtest.me and localhost, with their subdomains, are one site each.
        if (host.equals("localtest.me") || host.endsWith(".localtest.me")) return "localtest.me";
        if (host.equals("localhost") || host.endsWith(".localhost")) return "localhost";
        String[] labels = host.split("\\.", -1);
        if (labels.length <= 1) return host;
        // The lab: an IP inside an sslip.io / nip.io name.
        for (String suffix : new String[]{"sslip.io", "nip.io"}) {
            if (!host.equals(suffix) && !host.endsWith("." + suffix)) continue;
            int before = labels.length - 2;
            if (before <= 0) return host;
            if (before >= 4 && isOctet(labels[before - 4]) && isOctet(labels[before - 3]) && isOctet(labels[before - 2]) && isOctet(labels[before - 1])) {
                return labels[before - 4] + "." + labels[before - 3] + "." + labels[before - 2] + "." + labels[before - 1] + "." + suffix;
            }
            return labels[before - 1] + "." + suffix;
        }
        // The longest listed suffix decides (eTLD+1); otherwise the last two labels.
        for (int take = Math.min(labels.length - 1, 3); take >= 2; take--) {
            String suffix = join(labels, labels.length - take);
            if (MULTI_LABEL_SUFFIXES.contains(suffix)) return join(labels, labels.length - take - 1);
        }
        if (MULTI_LABEL_SUFFIXES.contains(host)) return host; // a page at the suffix itself (github.io): its own site
        return join(labels, labels.length - 2);
    }

    private static String join(String[] labels, int from) {
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, from); i < labels.length; i++) {
            if (b.length() > 0) b.append('.');
            b.append(labels[i]);
        }
        return b.toString();
    }

    /** The site of a web page's URL; null for anything but http(s). */
    public static boolean exportUrl(String url, Set<String> phoneOnly) {
        String site = siteOfUrl(url);
        return site != null && !phoneOnly.contains(site);
    }

    public static boolean exportHost(String host, Set<String> phoneOnly) {
        return host != null && !host.isEmpty() && !phoneOnly.contains(siteOfHost(host));
    }

    public static String siteOfUrl(String url) {
        String host = httpHost(url);
        return host != null ? siteOfHost(host) : null;
    }

    /** The host of an http(s) URL (lower case), or null. */
    public static String httpHost(String url) {
        if (url == null) return null;
        try {
            URI u = new URI(url.trim());
            String scheme = u.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            return host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** {@code scheme://host[:port]} of an http(s) URL (the default port left out), or null. */
    public static String origin(String url) {
        if (url == null) return null;
        try {
            URI u = new URI(url.trim());
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            int port = u.getPort();
            boolean defaultPort = port < 0 || (scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443);
            return scheme + "://" + host.toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A public suffix a cookie must never be set on (a mailbox setting a {@code .com} cookie): a single label, or a listed
     * multi-label suffix ({@code co.uk}, {@code github.io}, …).
     */
    public static boolean isPublicSuffix(String domain) {
        if (domain == null) return true;
        String d = domain.toLowerCase(Locale.ROOT);
        while (d.startsWith(".")) d = d.substring(1);
        while (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        if (d.isEmpty()) return true;
        if (d.equals("localhost") || isIPv4(d) || d.contains(":")) return false;
        if (!d.contains(".")) return true;
        return MULTI_LABEL_SUFFIXES.contains(d) || d.equals("sslip.io") || d.equals("nip.io");
    }

    /** A cookie's domain covers the host ({@code .example.com} and {@code example.com} cover {@code www.example.com}). */
    public static boolean cookieDomainMatches(String domain, String host) {
        if (domain == null || host == null) return false;
        String d = (domain.startsWith(".") ? domain.substring(1) : domain).toLowerCase(Locale.ROOT);
        String h = host.toLowerCase(Locale.ROOT);
        return !d.isEmpty() && (h.equals(d) || h.endsWith("." + d));
    }

    /** A cookie's identity: {@code name|domain|path}, lower case, the domain without its dot. */
    public static String cookieKey(String name, String domain, String path) {
        String d = domain == null ? "" : domain.startsWith(".") ? domain.substring(1) : domain;
        return (name + "|" + d + "|" + (path == null || path.isEmpty() ? "/" : path)).toLowerCase(Locale.ROOT);
    }

    static boolean isIPv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) if (!isOctet(p)) return false;
        return true;
    }

    static boolean isOctet(String label) {
        if (label == null || label.isEmpty() || label.length() > 3) return false;
        for (int i = 0; i < label.length(); i++) if (label.charAt(i) < '0' || label.charAt(i) > '9') return false;
        return Integer.parseInt(label) <= 255;
    }

    /**
     * The import filter (finding 12): state from the cloud is applied only for the sites of the hand-off it answers,
     * and for the hosts the phone itself named for those pages (an identity provider's cookie the page signed in with).
     */
    public static final class ImportFilter {
        public final Set<String> sites = new HashSet<String>();
        public final Set<String> hosts = new HashSet<String>();

        public ImportFilter(Iterable<String> sites, Iterable<String> hosts) {
            if (sites != null) for (String s : sites) if (s != null) this.sites.add(s.toLowerCase(Locale.ROOT));
            if (hosts != null) for (String h : hosts) if (h != null) this.hosts.add(h.toLowerCase(Locale.ROOT));
        }

        public boolean allowsCookieDomain(String domain) {
            if (domain == null || isPublicSuffix(domain)) return false;
            String bare = (domain.startsWith(".") ? domain.substring(1) : domain).toLowerCase(Locale.ROOT);
            if (sites.contains(siteOfHost(bare))) return true;
            for (String h : hosts) if (cookieDomainMatches(domain, h)) return true;
            return false;
        }

        public boolean allowsOrigin(String origin) {
            return allowsUrl(origin);
        }

        public boolean allowsUrl(String url) {
            String host = httpHost(url);
            if (host == null) return false;
            return sites.contains(siteOfHost(host)) || hosts.contains(host);
        }
    }
}
