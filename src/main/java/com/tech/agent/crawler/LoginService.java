package com.tech.agent.crawler;

import com.tech.agent.config.AgentProperties;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHeaders;

import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.cookie.Cookie;
import org.apache.http.impl.client.BasicCookieStore;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.client.LaxRedirectStrategy;
import org.apache.http.message.BasicNameValuePair;
import org.apache.http.util.EntityUtils;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Component
public class LoginService {
    private static final Logger log = LoggerFactory.getLogger(LoginService.class);

    private final BasicCookieStore cookieStore = new BasicCookieStore();

    private static final RequestConfig REQUEST_CONFIG = RequestConfig.custom()
            .setConnectTimeout(30000).setSocketTimeout(30000).setConnectionRequestTimeout(30000)
            .setRedirectsEnabled(true).build();

    public CloseableHttpClient buildHttpClient() {
        return HttpClients.custom()
                .setDefaultCookieStore(cookieStore)
                .setRedirectStrategy(new LaxRedirectStrategy())
                .setDefaultRequestConfig(REQUEST_CONFIG)
                .build();
    }

    public BasicCookieStore getCookieStore() {
        return cookieStore;
    }

    public boolean login(CloseableHttpClient httpClient, AgentProperties.SiteConfig siteConfig) {
        if (!siteConfig.isLoginEnabled()) {
            log.info("Login not enabled for site {}, skipping", siteConfig.getName());
            return true;
        }

        return formLogin(httpClient, siteConfig);
    }

    private boolean formLogin(CloseableHttpClient httpClient, AgentProperties.SiteConfig loginConfig) {
        String loginPageUrl = loginConfig.getLoginUrl();
        if (loginPageUrl == null || loginPageUrl.trim().isEmpty()) {
            log.warn("Form login enabled but no login URL provided");
            return false;
        }

        try {
            log.info("=== Step 1: Fetching login page: {} ===", loginPageUrl);

            String loginPageHtml;
            HttpClientContext context = new HttpClientContext();
            HttpGet getLoginPage = new HttpGet(loginPageUrl);
            try (CloseableHttpResponse response = httpClient.execute(getLoginPage, context)) {
                int statusCode = response.getStatusLine().getStatusCode();
                log.info("Login page response status: {}", statusCode);
                loginPageHtml = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                log.info("Login page HTML length: {} chars", loginPageHtml.length());
            }

            if (context.getRedirectLocations() != null && !context.getRedirectLocations().isEmpty()) {
                String lastRedirect = context.getRedirectLocations().get(context.getRedirectLocations().size() - 1).toString();
                log.info("Redirect detected! Final URL after redirects: {}", lastRedirect);
                loginPageUrl = lastRedirect;
            }

            log.info("Using effective login page URL: {}", loginPageUrl);

            boolean isCas = isCasLoginPage(loginPageHtml);
            if (isCas) {
                log.info("Detected CAS SSO login page - using CAS login flow");
                return casLogin(httpClient, loginConfig, loginPageUrl, loginPageHtml);
            } else {
                log.info("Using standard form login flow");
                return standardFormLogin(httpClient, loginConfig, loginPageUrl, loginPageHtml);
            }
        } catch (Exception e) {
            log.error("Form login failed", e);
            return false;
        }
    }

    private boolean isCasLoginPage(String html) {
        if (html == null) return false;
        String lower = html.toLowerCase();
        return lower.contains("/cas/") || lower.contains("cas/login")
                || lower.contains("central authentication")
                || lower.contains("统一身份认证")
                || (lower.contains("name=\"lt\"") && lower.contains("name=\"execution\""))
                || lower.contains("id=\"cas") || lower.contains("class=\"cas");
    }

    private boolean casLogin(CloseableHttpClient httpClient, AgentProperties.SiteConfig loginConfig,
                             String loginPageUrl, String loginPageHtml) {
        try {
            String actionUrl = extractFormAction(loginPageHtml, loginPageUrl);
            log.info("CAS form action URL: {}", actionUrl);

            List<BasicNameValuePair> params = new ArrayList<>();
            Document doc = Jsoup.parse(loginPageHtml);

            Element ltEl = doc.selectFirst("input[name=lt]");
            if (ltEl != null) {
                params.add(new BasicNameValuePair("lt", ltEl.val()));
                log.info("CAS lt token: {}...", ltEl.val().substring(0, Math.min(ltEl.val().length(), 20)));
            }

            Element executionEl = doc.selectFirst("input[name=execution]");
            if (executionEl != null) {
                params.add(new BasicNameValuePair("execution", executionEl.val()));
                log.info("CAS execution: {}...", executionEl.val().substring(0, Math.min(executionEl.val().length(), 30)));
            }

            params.add(new BasicNameValuePair("_eventId", "submit"));
            params.add(new BasicNameValuePair("submit", "登录"));
            params.add(new BasicNameValuePair(loginConfig.getUsernameField(), loginConfig.getUsername()));
            params.add(new BasicNameValuePair(loginConfig.getPasswordField(), loginConfig.getPassword()));

            if (loginConfig.isExtractCsrf()) {
                String csrfValue = extractCsrfToken(loginPageHtml, loginConfig.getCsrfFieldName());
                if (csrfValue != null) params.add(new BasicNameValuePair(loginConfig.getCsrfFieldName(), csrfValue));
            }

            extractHiddenFields(loginPageHtml, params);

            log.info("=== Step 2: Submitting CAS login form to: {} ===", actionUrl);

            HttpPost loginPost = new HttpPost(actionUrl);
            loginPost.setHeader("Content-Type", "application/x-www-form-urlencoded");
            loginPost.setHeader("Referer", loginPageUrl);
            loginPost.setHeader("Origin", extractOrigin(loginPageUrl));
            loginPost.setHeader(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            loginPost.setHeader(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9,en;q=0.8");
            loginPost.setEntity(new UrlEncodedFormEntity(params, StandardCharsets.UTF_8));

            HttpClientContext casContext = new HttpClientContext();
            try (CloseableHttpResponse response = httpClient.execute(loginPost, casContext)) {
                int statusCode = response.getStatusLine().getStatusCode();
                HttpEntity entity = response.getEntity();
                String body = EntityUtils.toString(entity, StandardCharsets.UTF_8);

                log.info("CAS login response status: {}", statusCode);
                log.info("CAS login response body length: {} chars", body.length());

                List<Cookie> cookies = cookieStore.getCookies();
                log.info("Cookies after CAS login: {} cookies", cookies.size());

                boolean hasTgcOrSession = false;
                for (Cookie c : cookies) {
                    log.info("Cookie: {}={} (domain={}, path={})",
                            c.getName(),
                            c.getValue().substring(0, Math.min(c.getValue().length(), 15)) + "...",
                            c.getDomain(), c.getPath());
                    String cn = c.getName().toLowerCase();
                    if (cn.contains("session") || cn.contains("jsessionid")
                            || cn.contains("tgc") || cn.contains("castgc")) {
                        hasTgcOrSession = true;
                    }
                }

                if (statusCode == 302 || statusCode == 301) {
                    log.info("CAS login successful (redirect detected)");
                } else if (statusCode == 200) {
                    boolean stillOnCasLogin = isCasLoginPage(body);
                    if (stillOnCasLogin) {
                        log.warn("CAS login failed - still on CAS login page");
                        return false;
                    }
                }

                if (!hasTgcOrSession) {
                    log.warn("CAS login may have failed - no session/TGC cookie found");
                    return false;
                }

                log.info("CAS login successful (session/TGC cookie found)");

                expandCookiePaths(cookies);

                String targetUrl = extractServiceUrl(loginPageUrl);
                if (targetUrl != null) {
                    log.info("Step 3: Establishing app session by directly visiting target URL: {}", targetUrl);
                    try {
                        HttpGet appGet = new HttpGet(targetUrl);
                        appGet.setHeader("Accept", "text/html,application/xhtml+xml");
                        appGet.setHeader("Accept-Language", "zh-CN,zh;q=0.9");
                        try (CloseableHttpResponse appResp = httpClient.execute(appGet)) {
                            int appStatus = appResp.getStatusLine().getStatusCode();
                            String appBody = EntityUtils.toString(appResp.getEntity(), StandardCharsets.UTF_8);
                            log.info("App page response: status={}, body length={}", appStatus, appBody.length());

                            List<Cookie> appCookies = cookieStore.getCookies();
                            log.info("Cookies after app visit: {} cookies", appCookies.size());
                            for (Cookie c : appCookies) {
                                log.info("App Cookie: {}={} (domain={}, path={})",
                                        c.getName(),
                                        c.getValue().substring(0, Math.min(c.getValue().length(), 15)) + "...",
                                        c.getDomain(), c.getPath());
                            }
                        }
                    } catch (Exception e) {
                        log.warn("App session establishment failed (non-critical): {}", e.getMessage());
                    }
                }

                return true;
            }
        } catch (Exception e) {
            log.error("CAS login failed", e);
            return false;
        }
    }

    private void expandCookiePaths(List<Cookie> cookies) {
        log.info("Cookie path expansion skipped because login is limited to form submission");
    }

    private String extractServiceUrl(String casLoginUrl) {
        try {
            if (casLoginUrl == null) return null;
            String lower = casLoginUrl.toLowerCase();
            if (lower.contains("service=")) {
                java.net.URI uri = new java.net.URI(casLoginUrl);
                String query = uri.getQuery();
                if (query != null) {
                    String[] pairs = query.split("&");
                    for (String pair : pairs) {
                        if (pair.toLowerCase().startsWith("service=")) {
                            String serviceUrl = java.net.URLDecoder.decode(
                                    pair.substring(8), "UTF-8");
                            log.info("Extracted service URL: {}", serviceUrl);
                            return stripHashFragment(serviceUrl);
                        }
                    }
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Failed to extract service URL", e);
            return null;
        }
    }

    private boolean standardFormLogin(CloseableHttpClient httpClient, AgentProperties.SiteConfig loginConfig,
                                      String loginPageUrl, String loginPageHtml) {
        try {
            String actionUrl = loginConfig.getActionUrl();
            if (actionUrl == null || actionUrl.trim().isEmpty()) {
                actionUrl = extractFormAction(loginPageHtml, loginPageUrl);
            } else {
                if (!actionUrl.startsWith("http")) actionUrl = resolveUrl(loginPageUrl, actionUrl);
            }

            List<BasicNameValuePair> params = new ArrayList<>();
            params.add(new BasicNameValuePair(loginConfig.getUsernameField(), loginConfig.getUsername()));
            params.add(new BasicNameValuePair(loginConfig.getPasswordField(), loginConfig.getPassword()));

            if (loginConfig.isExtractCsrf()) {
                String csrfValue = extractCsrfToken(loginPageHtml, loginConfig.getCsrfFieldName());
                if (csrfValue != null) params.add(new BasicNameValuePair(loginConfig.getCsrfFieldName(), csrfValue));
            }

            extractHiddenFields(loginPageHtml, params);

            log.info("Submitting login form to: {}", actionUrl);

            HttpPost loginPost = new HttpPost(actionUrl);
            loginPost.setHeader("Content-Type", "application/x-www-form-urlencoded");
            loginPost.setHeader("Referer", loginPageUrl);
            loginPost.setHeader("Origin", extractOrigin(loginPageUrl));
            loginPost.setHeader(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            loginPost.setHeader(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9,en;q=0.8");
            loginPost.setEntity(new UrlEncodedFormEntity(params, StandardCharsets.UTF_8));

            try (CloseableHttpResponse response = httpClient.execute(loginPost)) {
                int statusCode = response.getStatusLine().getStatusCode();
                HttpEntity entity = response.getEntity();
                String body = EntityUtils.toString(entity, StandardCharsets.UTF_8);
                log.info("Login response status: {}", statusCode);
                List<Cookie> cookies = cookieStore.getCookies();
                log.info("Cookies after login: {} cookies", cookies.size());
                if (statusCode == 302 || statusCode == 301) {
                    log.info("Login successful (redirect detected)");
                    return true;
                }
                if (statusCode == 200) {
                    boolean hasSession = cookies.stream().anyMatch(c -> {
                        String n = c.getName().toLowerCase();
                        return n.contains("session") || n.contains("jsessionid")
                                || n.contains("token") || n.contains("auth") || n.contains("sid");
                    });
                    if (hasSession) {
                        log.info("Login successful (session/auth cookie found)");
                        return true;
                    }
                    String lowerBody = body.toLowerCase();
                    if (!lowerBody.contains("type=\"password\"") && !lowerBody.contains("invalid")
                            && !lowerBody.contains("用户名或密码错误")) {
                        log.info("Login likely successful (no login form/error in response)");
                        return true;
                    }
                    log.warn("Login may have failed - login form still present in response");
                    return false;
                }
                return statusCode < 400;
            }
        } catch (Exception e) {
            log.error("Standard form login failed", e);
            return false;
        }
    }

    private String extractFormAction(String html, String baseUrl) {
        try {
            String cleanBaseUrl = stripHashFragment(baseUrl);
            Document doc = Jsoup.parse(html, cleanBaseUrl);
            Elements forms = doc.select("form");
            for (Element form : forms) {
                if (form.select("input[type=password]").isEmpty()) continue;
                String actionAttr = form.attr("action");
                if (actionAttr == null || actionAttr.trim().isEmpty()) {
                    log.info("Form has password field but no action attribute, using current page URL as action: {}", cleanBaseUrl);
                    return cleanBaseUrl;
                }
                String resolvedAction = resolveUrl(cleanBaseUrl, actionAttr);
                log.info("Auto-detected form action: {} (resolved from attr: {})", resolvedAction, actionAttr);
                return resolvedAction;
            }
            for (Element form : forms) {
                String actionAttr = form.attr("action");
                if (actionAttr != null && !actionAttr.trim().isEmpty()) {
                    return resolveUrl(cleanBaseUrl, actionAttr);
                }
            }
            String casEndpoint = detectCasEndpoint(html, cleanBaseUrl);
            if (casEndpoint != null) return casEndpoint;
        } catch (Exception e) {
            log.warn("Failed to extract form action", e);
        }
        log.warn("No form action found, using login page URL: {}", baseUrl);
        return stripHashFragment(baseUrl);
    }

    private String detectCasEndpoint(String html, String baseUrl) {
        if (html == null) return null;
        java.util.regex.Pattern casActionPattern = java.util.regex.Pattern.compile(
                "action=[\"']([^\"']*cas[^\"']*login[^\"']*)[\"']", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.regex.Matcher m = casActionPattern.matcher(html);
        if (m.find()) {
            String actionValue = m.group(1);
            log.info("Found CAS action via regex: {}", actionValue);
            return resolveUrl(baseUrl, actionValue);
        }
        if (html.contains("name=\"lt\"") || html.contains("name='lt'")) {
            log.info("Found CAS lt field - defaulting to /cas/login");
            return resolveUrl(baseUrl, "/cas/login");
        }
        return null;
    }

    private String stripHashFragment(String url) {
        if (url == null) return "";
        int hashIdx = url.indexOf('#');
        return hashIdx >= 0 ? url.substring(0, hashIdx) : url;
    }

    private String extractCsrfToken(String html, String csrfFieldName) {
        try {
            Document doc = Jsoup.parse(html);
            Element hidden = doc.selectFirst("input[name=" + csrfFieldName + "]");
            if (hidden != null) return hidden.val();
            Element meta = doc.selectFirst("meta[name=" + csrfFieldName + "]");
            if (meta != null) return meta.attr("content");
            Element metaHeader = doc.selectFirst("meta[name=_csrf_header]");
            if (metaHeader != null) {
                Element metaToken = doc.selectFirst("meta[name=_csrf]");
                if (metaToken != null) return metaToken.attr("content");
            }
            String[] commonCsrfNames = {"_csrf", "csrf_token", "csrfmiddlewaretoken", "authenticity_token",
                    "X-CSRF-Token", "X-CSRFToken", "_token", "csrfToken"};
            for (String name : commonCsrfNames) {
                Element el = doc.selectFirst("input[name=" + name + "]");
                if (el != null) return el.val();
            }
        } catch (Exception e) {
            log.warn("Failed to extract CSRF token", e);
        }
        return null;
    }

    private void extractHiddenFields(String html, List<BasicNameValuePair> params) {
        try {
            Document doc = Jsoup.parse(html);
            Elements hiddenInputs = doc.select("input[type=hidden]");
            List<String> existingNames = new ArrayList<>();
            for (BasicNameValuePair p : params) existingNames.add(p.getName());
            for (Element input : hiddenInputs) {
                String name = input.attr("name");
                String value = input.val();
                if (name != null && !name.isEmpty() && !existingNames.contains(name)) {
                    params.add(new BasicNameValuePair(name, value));
                    log.info("Auto-added hidden field: {}={}", name,
                            value.substring(0, Math.min(value.length(), 20)) + (value.length() > 20 ? "..." : ""));
                }
            }
        } catch (Exception e) {
            log.warn("Failed to extract hidden fields", e);
        }
    }

    private String extractOrigin(String url) {
        try {
            String cleanUrl = stripHashFragment(url);
            java.net.URI uri = new java.net.URI(cleanUrl);
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        } catch (Exception e) { return ""; }
    }

    private String resolveUrl(String baseUrl, String relativeUrl) {
        if (relativeUrl == null || relativeUrl.trim().isEmpty()) return baseUrl;
        if (relativeUrl.startsWith("http://") || relativeUrl.startsWith("https://")) return relativeUrl;
        try {
            java.net.URI base = new java.net.URI(baseUrl);
            if (relativeUrl.startsWith("/")) {
                return base.getScheme() + "://" + base.getHost()
                        + (base.getPort() > 0 ? ":" + base.getPort() : "") + relativeUrl;
            }
            return base.resolve(relativeUrl).toString();
        } catch (Exception e) { return relativeUrl; }
    }
}
