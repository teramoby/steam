(() => {
  "use strict";
  const header = document.querySelector(".site-header");
  const nav = document.querySelector(".nav-links");
  const menu = document.querySelector(".menu");
  const locale = document.body.dataset.locale;
  const remember = document.querySelector(".language-remember-input");
  const status = document.querySelector(".language-preference-status");
  const cookie = (name) =>
    document.cookie
      .split("; ")
      .find((part) => part.startsWith(name + "="))
      ?.split("=")[1];
  const saveLanguage = (value, persistent) => {
    const domain = location.hostname.endsWith(".speedle.io")
      ? "; Domain=.speedle.io"
      : "";
    const secure = location.protocol === "https:" ? "; Secure" : "";
    const options = `; Path=/; SameSite=Lax${domain}${secure}`;
    document.cookie = `speedle_locale=${value}${options}${persistent ? "; Max-Age=31536000" : ""}`;
    document.cookie = `speedle_locale_remember=${persistent ? "1" : "0"}${options}${persistent ? "; Max-Age=31536000" : "; Max-Age=0"}`;
  };
  remember.checked = cookie("speedle_locale_remember") === "1";
  if (
    location.pathname === "/" &&
    ["zh-CN", "zh"].includes(cookie("speedle_locale"))
  ) {
    location.replace("/zh/" + location.search + location.hash);
  }
  document.querySelectorAll(".language-row").forEach((link) => {
    link.addEventListener("click", () =>
      saveLanguage(link.lang, remember.checked),
    );
  });
  remember.addEventListener("change", () =>
    saveLanguage(locale === "zh" ? "zh-CN" : "en", remember.checked),
  );
  document.querySelector(".language-clear").addEventListener("click", () => {
    for (const domain of ["", "; Domain=.speedle.io"]) {
      for (const name of ["speedle_locale", "speedle_locale_remember"]) {
        document.cookie = `${name}=; Path=/; Max-Age=0; SameSite=Lax${domain}${location.protocol === "https:" ? "; Secure" : ""}`;
      }
    }
    remember.checked = false;
    status.textContent =
      locale === "zh" ? "已清除保存的语言" : "Saved language cleared";
  });
  const closePanels = () => {
    document
      .querySelectorAll(".products.open, .languages.open")
      .forEach((panel) => {
        panel.classList.remove("open");
        panel.querySelector("button").setAttribute("aria-expanded", "false");
      });
  };
  document
    .querySelectorAll(".products-button, .languages-button")
    .forEach((button) => {
      button.addEventListener("click", () => {
        const opening = button.getAttribute("aria-expanded") !== "true";
        closePanels();
        button.setAttribute("aria-expanded", String(opening));
        button.parentElement.classList.toggle("open", opening);
      });
      button.addEventListener("keydown", (event) => {
        if (event.key !== "ArrowDown") return;
        event.preventDefault();
        button.click();
        button.parentElement.querySelector("a").focus();
      });
    });
  menu.addEventListener("click", () => {
    const opening = menu.getAttribute("aria-expanded") !== "true";
    menu.setAttribute("aria-expanded", String(opening));
    menu.setAttribute(
      "aria-label",
      locale === "zh"
        ? opening
          ? "关闭导航"
          : "打开导航"
        : opening
          ? "Close navigation"
          : "Open navigation",
    );
    nav.classList.toggle("open", opening);
  });
  document.addEventListener("click", (event) => {
    if (!event.target.closest(".products, .languages")) closePanels();
  });
  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape") {
      const active = document.activeElement.closest(".products, .languages");
      closePanels();
      active?.querySelector("button").focus();
      nav.classList.remove("open");
      menu.setAttribute("aria-expanded", "false");
    }
  });
  nav.querySelectorAll('a[href^="#"]').forEach((link) =>
    link.addEventListener("click", () => {
      nav.classList.remove("open");
      menu.setAttribute("aria-expanded", "false");
    }),
  );
  header.classList.add("navigation-ready");
  const examples = JSON.parse(
    document.querySelector("#example-data").textContent,
  );
  const tabs = [...document.querySelectorAll("[data-example]")];
  const selectExample = (button) => {
    tabs.forEach((tab) => {
      tab.setAttribute("aria-selected", String(tab === button));
      tab.tabIndex = tab === button ? 0 : -1;
    });
    document.querySelector("#example-code").textContent =
      examples[Number(button.dataset.example)];
    document
      .querySelector("#example-panel")
      .setAttribute("aria-labelledby", button.id);
  };
  tabs.forEach((button, index) => {
    button.addEventListener("click", () => selectExample(button));
    button.addEventListener("keydown", (event) => {
      if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key))
        return;
      event.preventDefault();
      const next =
        event.key === "Home"
          ? 0
          : event.key === "End"
            ? tabs.length - 1
            : (index + (event.key === "ArrowRight" ? 1 : -1) + tabs.length) %
              tabs.length;
      tabs[next].focus();
      selectExample(tabs[next]);
    });
  });
  document.querySelectorAll("[data-copy-target]").forEach((button) =>
    button.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(
          document.getElementById(button.dataset.copyTarget).textContent,
        );
        button.textContent = document.body.dataset.copied;
        setTimeout(() => {
          button.textContent = document.body.dataset.copy;
        }, 1800);
      } catch {
        button.textContent =
          locale === "zh" ? "请选择文字复制" : "Select text to copy";
      }
    }),
  );
})();
