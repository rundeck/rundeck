import type { StorybookConfig } from "@storybook/vue3-webpack5";
import remarkGfm from "remark-gfm";
import Path from "path";
const config: StorybookConfig = {
  stories: [
    "../src/library/components/primeVue/**/*.mdx",
    "../src/library/components/primeVue/**/*.stories.@(js|jsx|mjs|ts|tsx)",
    "../src/app/**/*.mdx",
    "../src/app/**/*.stories.@(js|jsx|mjs|ts|tsx)",
  ],
  staticDirs: [
    { from: "../../../../grails-app/assets", to: "public" },
    { from: "../../../../grails-spa/gradle-build/spa/provided", to: "public/provided" },
    { from: "../src/library/theme/images", to: "public/library/theme/images" },
  ],
  addons: [
    "@storybook/addon-webpack5-compiler-swc",
    {
      name: "@storybook/addon-essentials",
      options: {
        backgrounds: false,
      },
    },
    {
      name: "@storybook/addon-styling-webpack",
      options: {
        rules: [
          {
            test: /\.css$/,
            sideEffects: true,
            use: [
              require.resolve("style-loader"),
              {
                loader: require.resolve("css-loader"),
                options: {},
              },
            ],
          },
          {
            test: /\.s[ac]ss$/,
            sideEffects: true,
            use: [
              require.resolve("style-loader"),
              {
                loader: require.resolve("css-loader"),
                options: {
                  importLoaders: 2,
                  // app.scss (the app theme) has url() references written for
                  // the Grails asset pipeline (fonts/images that are not
                  // resolvable by webpack here), so leave those untouched.
                  url: {
                    filter: (_url: string, resourcePath: string) =>
                      !resourcePath.includes(Path.join("library", "theme", "scss")),
                  },
                },
              },
              require.resolve("resolve-url-loader"),
              {
                loader: require.resolve("sass-loader"),
                options: {
                  // Want to add more Sass options? Read more here: https://webpack.js.org/loaders/sass-loader/#options
                  implementation: require("sass"),
                  sourceMap: true,
                  sassOptions: {},
                },
              },
            ],
          },
        ],
      },
    },
    "@storybook/addon-a11y",
    {
      name: "@storybook/addon-docs",
      options: {
        mdxPluginOptions: {
          mdxCompileOptions: {
            remarkPlugins: [remarkGfm],
          },
        },
      },
    },
    "storybook-addon-cookie",
    "storybook-addon-mock",
  ],
  framework: {
    name: "@storybook/vue3-webpack5",
    options: {},
  },
  features: {
    backgroundsStoryGlobals: true,
  },
  webpackFinal: async (config) => {
    config.resolve.alias = {
      ...config.resolve.alias,
      "@": Path.resolve(__dirname, "../src"),
    };

    return config;
  },
};
export default config;
