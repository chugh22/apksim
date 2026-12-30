package dev.apksim.art;

import java.io.*;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Portable unit tests for ART's WebView transport, error mapping, history, and package visibility. */
public final class WebOnlineTest {
  private static void expect(Object want, Object got) {
    if (!Objects.equals(want, got)) throw new AssertionError("expected " + want + ", got " + got);
  }

  private static void checkLocations() {
    expect("https://other.test/next", WebTransport.resolveLocation("https://web.test/a/b", "https://other.test/next"));
    expect("https://web.test/a/c", WebTransport.resolveLocation("https://web.test/a/b", "c"));
    expect("https://web.test/top?q=1#h", WebTransport.resolveLocation("https://web.test/a/b", "../top?q=1#h"));
    expect("app://done", WebTransport.resolveLocation("http://127.0.0.1:8080/app", "app://done"));
    expect("myapp://cb?code=1", WebTransport.resolveLocation("https://web.test/redirect", "myapp://cb?code=1"));
    expect("content://pkg.shared/some", WebTransport.resolveLocation("https://web.test/redirect", "content://pkg.shared/some"));
    expect("https://web.test/p", WebTransport.resolveLocation("https://web.test/a", "https://web.test:443/p"));
  }

  private static void checkHosts() {
    expect(true, WebTransport.thisMacHost("http://127.0.0.1:8080/headers"));
    expect(true, WebTransport.thisMacHost("http://[::1]:8080/headers"));
    expect(false, WebTransport.thisMacHost("https://localhost/app"));
    expect(false, WebTransport.thisMacHost("https://web.apksim.test/ok"));
  }

  private static void checkHttpResponse() throws Exception {
    ByteArrayOutputStream gz = new ByteArrayOutputStream();
    try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
      out.write("zipped body".getBytes(StandardCharsets.UTF_8));
    }
    byte[] payload = gz.toByteArray();
    String head = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + payload.length
        + "\r\nSet-Cookie: a=1; Path=/\r\nX-Test: yes\r\n\r\n";
    ByteArrayOutputStream raw = new ByteArrayOutputStream();
    raw.write(head.getBytes(StandardCharsets.ISO_8859_1));
    raw.write(payload);
    List<String> cookies = new ArrayList<>();
    try (WebTransport.Response res = WebTransport.response(new ByteArrayInputStream(raw.toByteArray()), "GET", cookies::add)) {
      expect(200, res.status());
      expect("OK", res.reason());
      expect(null, res.headers().get("Content-Encoding"));
      expect(null, res.headers().get("Content-Length"));
      expect("yes", res.headers().get("X-Test"));
      expect(List.of("a=1; Path=/"), cookies);
      expect("zipped body", new String(res.body().readAllBytes(), StandardCharsets.UTF_8));
    }
    // Custom status code (e.g. 999) and chunked encoding.
    String chunked = "HTTP/1.1 999 Custom\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n";
    try (WebTransport.Response res = WebTransport.response(
        new ByteArrayInputStream(chunked.getBytes(StandardCharsets.ISO_8859_1)), "GET", c -> {})) {
      expect(999, res.status());
      expect("hello", new String(res.body().readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static void checkOfflineGating() throws Exception {
    Vm vm = new Vm(List.of(), "dev.apksim.test");
    vm.network = false;
    vm.nativeWebView = true;
    boolean threw = false;
    try {
      vm.webTransport.fetch(vm, "http://127.0.0.1:1/", "GET", Map.of(), null, null, c -> {}, s -> {});
    } catch (WebTransport.TransportException e) {
      threw = e.nsError == -1009;
    }
    if (!threw) throw new AssertionError("expected offline refusal");
    WebTransport.Failure f = vm.webTransport.failure("http://127.0.0.1:1/", 0);
    if (f == null || f.reason() != WebTransport.Reason.OFFLINE) throw new AssertionError("missing offline failure: " + f);
    if (!Packages.hasWebView(vm)) throw new AssertionError("expected WebView package when nativeWebView is true");
  }

  private static void checkErrors() {
    expect("Webpage not available", WebErrors.title(Locale.US));
    String pt = WebErrors.title(Locale.forLanguageTag("pt-BR"));
    if (pt.isEmpty() || pt.equals("Webpage not available")) throw new AssertionError("expected localized pt-BR title, got " + pt);
    WebErrors e = WebErrors.of("NSURLErrorDomain", -1004, "https://refused.test/", null, 0);
    expect(-6, e.code());
    expect("net::ERR_CONNECTION_REFUSED", e.text());
    WebErrors cert = WebErrors.of("NSURLErrorDomain", -1202, "https://bad.test/", null, 0);
    expect(-11, cert.code());
    expect("net::ERR_CERT_AUTHORITY_INVALID", cert.text());
    WebErrors missing = WebErrors.of(WebErrors.FILE_DOMAIN, WebErrors.FILE_NOT_FOUND, "file:///x", null, 0);
    expect(-1, missing.code());
    expect("net::ERR_FILE_NOT_FOUND", missing.text());
  }

  private static void checkHistory() {
    WebHistory h = new WebHistory();
    WebHistory.Entry e1 = h.arrived(true, null, "https://a.test/", 1, false);
    e1.url = e1.original = "https://a.test/";
    e1.title = "A";
    WebHistory.Entry e2 = h.arrived(true, null, "https://b.test/", 2, false);
    e2.url = e2.original = "https://b.test/";
    e2.title = "B";
    expect(1, h.currentIndex());
    expect(true, h.from(null, -1) != null);
    expect(false, h.from(null, 1) != null);
    byte[] saved = h.save();
    WebHistory restored = new WebHistory();
    expect(true, restored.restore(saved));
    expect(1, restored.currentIndex());
    expect("https://b.test/", restored.current().url);
    expect("A", restored.from(null, -1).title);
    expect(false, restored.restore(new byte[]{0, 0, 0, 1, 0}));
  }

  private static void checkWebSocketSecurityAndLifecycle() throws Exception {
    // Reject CRLF header injection in subprotocol, duplicate protocols, and CRLF in Origin.
    boolean rejected = false;
    try {
      WebTransport.validateWebSocketHead("/ws", "127.0.0.1", "dGhlIHNhbXBsZSBub25jZQ==",
          "https://app.test", "UA", null, List.of("chat\r\nOrigin: https://evil.test"));
    } catch (IOException expected) {
      rejected = true;
    }
    if (!rejected) throw new AssertionError("expected CRLF subprotocol injection to be rejected");
    boolean dupRejected = false;
    try {
      WebTransport.validateWebSocketHead("/ws", "127.0.0.1", "dGhlIHNhbXBsZSBub25jZQ==",
          "https://app.test", "UA", null, List.of("chat", "chat"));
    } catch (IOException expected) {
      dupRejected = true;
    }
    if (!dupRejected) throw new AssertionError("expected duplicate subprotocols to be rejected");
    boolean originRejected = false;
    try {
      WebTransport.validateWebSocketHead("/ws", "127.0.0.1", "dGhlIHNhbXBsZSBub25jZQ==",
          "https://app.test\r\nX-Inject: 1", "UA", null, List.of("chat"));
    } catch (IOException expected) {
      originRejected = true;
    }
    if (!originRejected) throw new AssertionError("expected CRLF Origin injection to be rejected");
    WebTransport.validateWebSocketHead("/ws?q=1", "127.0.0.1", "dGhlIHNhbXBsZSBub25jZQ==",
        "https://app.test", "UA", "a=1", List.of("chat", "superchat"));
  }

  private static void checkNetworkHostAllowedWithoutOnlineWebView() {
    new Main().parse(new String[]{"--engine", "art", "--no-defaults", "--headless",
        "--network-host", "api.example.test=127.0.0.1:8080", "testapks/keyboard-fixture/keyboard-fixture.apk"});
  }

  private static void checkWebMessageOriginRulesAndPorts() {
    expect("*", WebMessages.normalizeTargetOrigin(""));
    expect("*", WebMessages.normalizeTargetOrigin("*"));
    expect("https://example.test", WebMessages.normalizeTargetOrigin("https://Example.Test:443/path?q=1"));
    expect("http://a.test:8080", WebMessages.normalizeTargetOrigin("http://A.Test:8080/x"));
    expect(null, WebMessages.normalizeTargetOrigin("not-a-uri"));

    expect("*", WebMessages.normalizeRule("*"));
    expect("https://app.example.test", WebMessages.normalizeRule("https://APP.Example.Test:443"));
    expect("https://*.example.test", WebMessages.normalizeRule("https://*.Example.Test"));
    expect("http://*.example.test:8080", WebMessages.normalizeRule("http://*.example.test:8080"));
    expect(true, WebMessages.matchesAny("https://sub.example.test", List.of("https://*.example.test")));
    expect(false, WebMessages.matchesAny("https://example.test", List.of("https://*.example.test")));
    expect(false, WebMessages.matchesAny("https://evil-example.test", List.of("https://*.example.test")));
    expect(false, WebMessages.matchesAny("http://sub.example.test", List.of("https://*.example.test")));
    expect(true, WebMessages.matchesAny("null", List.of("*")));
    for (String bad : List.of("", "ftp://example.test", "https://example.test/path", "https://user@example.test", "https://*")) {
      boolean threw = false;
      try { WebMessages.normalizeRule(bad); }
      catch (Vm.Thrown expected) { threw = true; }
      if (!threw) throw new AssertionError("expected invalid origin rule rejected: " + bad);
    }

    // In-guest WebMessagePort transfer state checks and PrintDocumentAdapter smoke test (no native browser needed).
    Vm vm = new Vm(List.of(), "dev.apksim.test");
    vm.framework.launch("Landroid/app/Activity;");
    Vm.Obj activity = vm.framework.stack.element().activity;
    Vm.Obj peer = vm.construct("Landroid/webkit/WebView;", "(Landroid/content/Context;)V", activity);
    Web web = (Web) peer.data;
    Object[] pair = web.createWebMessageChannel();
    expect(1, vm.call(pair[0], "canTransfer", "()Z"));
    vm.call(pair[0], "close", "()V");
    expect(0, vm.call(pair[0], "canTransfer", "()Z"));
    // Posting a message with a closed port must throw IllegalStateException.
    Object[] badPorts = (Object[]) Interpreter.newArray(vm, "[Landroid/webkit/WebMessagePort;", 1);
    badPorts[0] = pair[0];
    Vm.Obj badMsg = vm.construct("Landroid/webkit/WebMessage;", "(Ljava/lang/String;[Landroid/webkit/WebMessagePort;)V", "x", (Object) badPorts);
    boolean closedThrew = false;
    try { web.postWebMessage(badMsg, GuestUri.parse("*")); }
    catch (Vm.Thrown expected) { closedThrew = true; }
    if (!closedThrew) throw new AssertionError("expected closed port transfer rejection");
    // ServiceWorkerWebSettings defaults and permission check without INTERNET.
    Vm.Obj sw = WebControllers.Workers.getInstance(vm);
    Vm.Obj swSettings = (Vm.Obj) vm.call(sw, "getServiceWorkerWebSettings", "()Landroid/webkit/ServiceWorkerWebSettings;");
    expect(-1, vm.call(swSettings, "getCacheMode", "()I"));
    expect(1, vm.call(swSettings, "getAllowContentAccess", "()Z"));
    expect(1, vm.call(swSettings, "getAllowFileAccess", "()Z"));
    // PrintDocumentAdapter returned non-null even without nativeWebView.
    Vm.Obj adapter = web.createPrintDocumentAdapter("doc");
    if (adapter == null) throw new AssertionError("expected non-null PrintDocumentAdapter");
  }

  private static void checkHeadersAndFramingEdgeCases() throws Exception {
    expect(true, WebTransport.header("X-Custom", "value-1"));
    expect(false, WebTransport.header("Connection", "keep-alive"));
    expect(false, WebTransport.header("Cookie", "a=1"));
    expect(false, WebTransport.header("Transfer-Encoding", "chunked"));
    expect(false, WebTransport.header("X-Bad", "a\r\nb"));
    expect(false, WebTransport.header("Bad Name", "v"));

    // 100 Continue followed by 204 No Content and multiple Set-Cookie + merged Vary headers.
    String wire = "HTTP/1.1 100 Continue\r\n\r\n"
        + "HTTP/1.1 204 No Content\r\n"
        + "Set-Cookie: a=1; Path=/\r\n"
        + "Set-Cookie: b=2; Path=/; HttpOnly\r\n"
        + "Vary: Origin\r\n"
        + "Vary: Accept-Encoding\r\n\r\n";
    List<String> cookies = new ArrayList<>();
    try (WebTransport.Response res = WebTransport.response(
        new ByteArrayInputStream(wire.getBytes(StandardCharsets.ISO_8859_1)), "GET", cookies::add)) {
      expect(204, res.status());
      expect(List.of("a=1; Path=/", "b=2; Path=/; HttpOnly"), cookies);
      expect("Origin, Accept-Encoding", res.headers().get("Vary"));
      expect(0, res.body().readAllBytes().length);
    }
  }

  private static void checkProxyOverrideRulesAndRouting() throws Exception {
    Vm vm = new Vm(List.of(), "dev.apksim.test");
    vm.nativeWebView = true;
    vm.network = vm.networkAllowed = true;

    // 1. SupportLibReflectionUtil advertises PROXY_OVERRIDE & PROXY_OVERRIDE_REVERSE_BYPASS and wires ProxyController.
    Vm.Obj factory = (Vm.Obj) vm.callStatic(Web.GLUE, "createWebViewProviderFactory", "()Ljava/lang/reflect/InvocationHandler;");
    Method getFeatures = ProxyFactoryStub.class.getMethod("getSupportedFeatures");
    Object[] feats = (Object[]) vm.call(factory, "invoke", "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
        null, getFeatures, null);
    Set<String> featSet = new HashSet<>();
    for (Object f : feats) featSet.add((String) Interpreter.identity(f));
    if (!featSet.contains("PROXY_OVERRIDE") || !featSet.contains("PROXY_OVERRIDE_REVERSE_BYPASS"))
      throw new AssertionError("missing proxy features: " + featSet);

    Method getProxy = ProxyFactoryStub.class.getMethod("getProxyController");
    Vm.Obj controller = (Vm.Obj) vm.call(factory, "invoke", "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;",
        null, getProxy, null);
    if (controller == null) throw new AssertionError("null proxy controller");

    // 2. Unit test rule selection, bypass rules, implicit loopback bypass, <-loopback>, and reverseBypass.
    vm.webTransport.setProxyOverride(
        new String[][]{{"http", "http://127.0.0.1:8888"}, {"https", "127.0.0.1:8443"}},
        new String[]{"*.skip.test", "<local>"}, false);
    WebTransport.ProxyRule r1 = vm.webTransport.selectProxy("http", "example.com", 80);
    if (r1 == null || !r1.host().equals("127.0.0.1") || r1.port() != 8888) throw new AssertionError("unexpected http proxy: " + r1);
    WebTransport.ProxyRule r2 = vm.webTransport.selectProxy("https", "example.com", 443);
    if (r2 == null || !r2.host().equals("127.0.0.1") || r2.port() != 8443) throw new AssertionError("unexpected https proxy: " + r2);
    expect(null, vm.webTransport.selectProxy("http", "api.skip.test", 80));
    expect(null, vm.webTransport.selectProxy("http", "intranet", 80)); // <local>
    expect(null, vm.webTransport.selectProxy("http", "127.0.0.1", 8080)); // implicit loopback bypass

    // <-loopback> allows proxying localhost / 127.0.0.1.
    vm.webTransport.setProxyOverride(
        new String[][]{{"*", "http://127.0.0.1:9999"}},
        new String[]{"<-loopback>"}, false);
    WebTransport.ProxyRule r3 = vm.webTransport.selectProxy("http", "127.0.0.1", 8080);
    if (r3 == null || r3.port() != 9999) throw new AssertionError("expected loopback proxied with <-loopback>: " + r3);

    // reverseBypass: only hosts matching bypassRules use the proxy.
    vm.webTransport.setProxyOverride(
        new String[][]{{"*", "http://127.0.0.1:9999"}},
        new String[]{"*.proxied.test"}, true);
    if (vm.webTransport.selectProxy("http", "a.proxied.test", 80) == null) throw new AssertionError("expected reverse-bypass match");
    expect(null, vm.webTransport.selectProxy("http", "other.test", 80));

    // direct:// rule bypasses proxy.
    vm.webTransport.setProxyOverride(new String[][]{{"http", "direct://"}, {"*", "http://127.0.0.1:9999"}}, new String[0], false);
    expect(null, vm.webTransport.selectProxy("http", "example.com", 80));
    if (vm.webTransport.selectProxy("https", "example.com", 443) == null) throw new AssertionError("expected https rule after direct://");

    // Invalid rule rejected.
    boolean badThrew = false;
    try { vm.webTransport.setProxyOverride(new String[][]{{"ftp", "http://127.0.0.1:8080"}}, new String[0], false); }
    catch (Vm.Thrown expected) { badThrew = true; }
    if (!badThrew) throw new AssertionError("expected invalid proxy scheme filter rejected");

    // Clear restores direct routing.
    vm.webTransport.clearProxyOverride();
    expect(null, vm.webTransport.selectProxy("http", "example.com", 80));
  }

  private interface ProxyFactoryStub {
    String[] getSupportedFeatures();
    java.lang.reflect.InvocationHandler getProxyController();
  }

  private static void checkIconCacheLifetimeAndFileTitles() {
    if (WebIcons.lifetime(Map.of("Cache-Control", "public, max-age=60")) <= 0)
      throw new AssertionError("expected positive lifetime for public, max-age=60");
    expect(0L, WebIcons.lifetime(Map.of("Cache-Control", "private, max-age=60")));
    expect(0L, WebIcons.lifetime(Map.of("Cache-Control", "public, max-age=60, no-store")));
    expect(0L, WebIcons.lifetime(Map.of("Cache-Control", "public, max-age=60", "Vary", "Cookie")));
    expect(0L, WebIcons.lifetime(Map.of("Cache-Control", "public, max-age=60", "Set-Cookie", "a=1")));
    expect(0L, WebIcons.lifetime(Map.of("Cache-Control", "public, max-age=60", "Age", "60")));
    expect("readme.html", WebHistory.title("", "file:///data/app/readme.html?x=1#top"));
    expect("example.com/a", WebHistory.title("", "https://example.com/a"));
    expect("Custom", WebHistory.title("Custom", "file:///data/app/readme.html"));
  }

  private static void checkWebViewClientMissingOptionalClassResilience() {
    // A WebViewClient subclass declaring an unused method referencing a missing optional class must not fail loadUrl/asks().
    Vm vm = new Vm(List.of(), "dev.apksim.test");
    vm.framework.launch("Landroid/app/Activity;");
    Vm.Obj activity = vm.framework.stack.element().activity;
    Vm.Obj peer = vm.construct("Landroid/webkit/WebView;", "(Landroid/content/Context;)V", activity);
    Web web = (Web) peer.data;
    // Dynamic.Target client without shouldInterceptRequest works cleanly.
    Vm.Obj client = vm.valueObject("Landroid/webkit/WebViewClient;");
    client.data = new Dynamic.Target() {
      @Override public boolean matches(String key) { return key.startsWith("onPage"); }
      @Override public Object call(Vm guest, String key, Object[] words) { return null; }
    };
    web.setWebViewClient(client);
    expect(false, web.asks());
    web.loadUrl("about:blank");
    // Unloaded/missing class type on client.type must not crash asks() or loadUrl().
    Vm.Obj broken = vm.valueObject("Lcom/missing/OptionalWebViewClient;");
    web.setWebViewClient(broken);
    expect(false, web.asks()); // must not throw LinkageError / NoClassDefFoundError
    web.setWebViewClient(null);
    web.destroy();
  }

  public static void main(String[] args) throws Exception {
    checkLocations();
    checkHosts();
    checkHttpResponse();
    checkOfflineGating();
    checkErrors();
    checkHistory();
    checkWebSocketSecurityAndLifecycle();
    checkNetworkHostAllowedWithoutOnlineWebView();
    checkWebMessageOriginRulesAndPorts();
    checkHeadersAndFramingEdgeCases();
    checkProxyOverrideRulesAndRouting();
    checkIconCacheLifetimeAndFileTitles();
    checkWebViewClientMissingOptionalClassResilience();
    System.out.println("ART online WebView helpers passed");
  }
}
