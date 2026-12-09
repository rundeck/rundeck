import type { Preview } from "@storybook/vue3";
import { setup } from "@storybook/vue3";
import PrimeVue from "primevue/config";
import Lara from "@primeuix/themes/lara";

// Same order as the app bundle (src/app/components/theme/main.ts): the SCSS
// theme defines the semantic vars (--grey-*, --font-color, --background-color-lvl*),
// then the token sheets layer on top.
import "../src/library/theme/scss/app.scss";
import "../src/library/theme/tokens.css";
import "../src/library/theme/tokens-rundeck.css";
import "../src/library/theme/typography.css";
import "../src/library/theme/primeVue.css";
import "./storybook.css";
import 'primeicons/primeicons.css';
import {initI18n} from "../src/app/utilities/i18n";

import Tooltip from "primevue/tooltip";

const preview: Preview = {
  initialGlobals: {
    theme: "light",
  },
  globalTypes: {
    theme: {
      description: "Rundeck color theme (sets data-color-theme on <html>)",
      toolbar: {
        title: "Theme",
        icon: "circlehollow",
        items: [
          { value: "light", title: "Light", icon: "sun" },
          { value: "dark", title: "Dark", icon: "moon" },
        ],
        dynamicTitle: true,
      },
    },
  },
  decorators: [
    (story, context) => {
      // Single source of truth for the preview theme (the storybook-dark-mode
      // addon was removed so it cannot drift). Drive both mechanisms:
      // - data-color-theme: what the app's ThemeStore sets (semantic CSS vars)
      // - .dark/.light class: PrimeVue's darkModeSelector (".dark") and the
      //   docs background rules in storybook.css
      const theme = context.globals.theme === "dark" ? "dark" : "light";
      const root = document.documentElement;
      root.dataset.colorTheme = theme;
      root.classList.remove("dark", "light");
      root.classList.add(theme);
      return { template: "<story />" };
    },
  ],
  parameters: {
    controls: {
      matchers: {
        color: /(background|color)$/i,
        date: /Date$/i,
      },
    },
    docs: {
      toc: {
        headingSelector: "h2, h3",
        ignoreSelector: "h2.sbdocs-subtitle",
        title: "Jump to Section",
        disable: false,
      },
      source: {
        type: "auto",
      },
    },
    options: {
      storySort: {
        method: "alphabetical",
        order: ["Docs"],
      },
    },
  },
};

const i18n = initI18n();

setup((app) => {
  app.directive("tooltip", Tooltip);
  app.use(PrimeVue, {
    theme: {
      preset: Lara,
      options: {
        prefix: "p",
        cssLayer: true,
        darkModeSelector: ".dark",
      },
    },
  });
  app.use(i18n);
});

export default preview;
