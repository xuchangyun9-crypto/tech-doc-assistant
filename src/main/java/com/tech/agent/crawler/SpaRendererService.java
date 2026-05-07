package com.tech.agent.crawler;

import com.tech.agent.config.AgentProperties;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.File;
import java.util.List;
import java.util.concurrent.*;

@Component
public class SpaRendererService {
    private static final Logger log = LoggerFactory.getLogger(SpaRendererService.class);

    private static final String DEFAULT_CHROME_DRIVER_PATH =
            "D:" + File.separator + "IDEA" + File.separator + "project" + File.separator
                    + "test" + File.separator + "ai-notewise" + File.separator
                    + "chromedriver" + File.separator + "chromedriver-win64"
                    + File.separator + "chromedriver.exe";

    @Autowired
    private AgentProperties agentProperties;

    @Autowired
    private LoginService loginService;

    private WebDriver driver;
    private volatile boolean initialized = false;

    public boolean init() {
        if (initialized) return true;
        try {
            log.info("Setting up ChromeDriver from: {}", DEFAULT_CHROME_DRIVER_PATH);
            System.setProperty("webdriver.chrome.driver", DEFAULT_CHROME_DRIVER_PATH);

            ChromeOptions options = new ChromeOptions();
            options.setBinary("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe");
            options.addArguments("--headless=new");
            options.addArguments("--disable-gpu");
            options.addArguments("--no-sandbox");
            options.addArguments("--window-size=1920,1080");
            options.addArguments("--remote-allow-origins=*");

            driver = new ChromeDriver(options);
            driver.manage().timeouts().pageLoadTimeout(30, TimeUnit.SECONDS);

            injectCookies();

            initialized = true;
            log.info("ChromeDriver ready");
            return true;
        } catch (Exception e) {
            log.error("ChromeDriver init error: {}", e.getMessage(), e);
            return false;
        }
    }

    private void injectCookies() {
        try {
            List<org.apache.http.cookie.Cookie> cookies = loginService.getCookieStore().getCookies();
            if (cookies == null || cookies.isEmpty()) return;

            String domain = getDomain(cookies);
            driver.get("https://" + domain);
            driver.manage().deleteAllCookies();

            for (org.apache.http.cookie.Cookie c : cookies) {
                if (c.getName() == null || c.getValue() == null) continue;
                try {
                    driver.manage().addCookie(new org.openqa.selenium.Cookie.Builder(
                            c.getName(), c.getValue())
                            .domain(normalizeDomain(c.getDomain()))
                            .path(c.getPath() != null ? c.getPath() : "/")
                            .isSecure(false).build());
                } catch (Exception ignored) {}
            }
            driver.navigate().refresh();
            try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            log.info("Injected {} cookies into ChromeDriver", cookies.size());
        } catch (Exception e) {
            log.warn("Cookie injection error: {}", e.getMessage());
        }
    }

    private String getDomain(List<org.apache.http.cookie.Cookie> cookies) {
        for (org.apache.http.cookie.Cookie c : cookies) {
            if (c.getDomain() != null && !c.getDomain().isEmpty())
                return c.getDomain().startsWith(".") ? c.getDomain().substring(1) : c.getDomain();
        }
        return "nvwa.jiuqi.com.cn";
    }

    private String normalizeDomain(String d) {
        return d != null && d.startsWith(".") ? d.substring(1) : (d != null ? d : "");
    }

    public String render(String url) {
        if (!initialized) {
            log.warn("ChromeDriver not initialized, cannot render SPA");
            return null;
        }
        try {
            log.info("Rendering SPA: {}", url);
            driver.get(url);

            for (int i = 0; i < 20; i++) {
                Thread.sleep(1000);
                boolean done = (Boolean) ((JavascriptExecutor) driver)
                        .executeScript("return document.readyState === 'complete'");
                if (done && i >= 5) break;
            }

            try {
                ((JavascriptExecutor) driver).executeScript("window.scrollTo(0, document.body.scrollHeight)");
                Thread.sleep(1000);
            } catch (Exception ignored) {}

            String html = driver.getPageSource();
            log.info("SPA rendered: {} chars", html.length());
            return html;
        } catch (Exception e) {
            log.warn("Render failed: {} - {}", url, e.getMessage());
            return null;
        }
    }

    @PreDestroy
    public void close() {
        if (driver != null) { try { driver.quit(); } catch (Exception ignored) {} driver = null; }
        initialized = false;
    }
}
