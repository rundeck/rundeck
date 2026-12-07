import type { Meta, StoryObj } from "@storybook/vue3";
import { ref } from "vue";

import PtEntityAutoComplete from "./PtEntityAutoComplete.vue";
import type { EntitySuggestion } from "./PtEntityAutoCompleteTypes";

/** Sample entities: any object shape works, the props name the keys to read. */
const jobs: EntitySuggestion[] = [
  { uuid: "a1", name: "Restart web tier", group: "ops/web" },
  { uuid: "a2", name: "Rotate logs", group: "ops/maintenance" },
  { uuid: "a3", name: "Deploy release", group: "release" },
  { uuid: "a4", name: "Backup database", group: "ops/db", archived: true },
  { uuid: "a5", name: "Clear cache", group: "ops/web" },
];

/** Stands in for a server-side search: filters by name, case-insensitive. */
const searchJobs = (query: string): Promise<EntitySuggestion[]> =>
  Promise.resolve(
    jobs.filter((job) => job.name.toLowerCase().includes(query.toLowerCase())),
  );

const meta: Meta<typeof PtEntityAutoComplete> = {
  title: "EntityAutoComplete",
  component: PtEntityAutoComplete,
  parameters: {
    componentSubtitle:
      "A wrapper around PrimeVue AutoComplete for searching entities. It keeps the whole picked object, matches against the full input, and supports single or multiple selection.",
    actions: {
      disable: true,
    },
    controls: {
      disable: true,
    },
  },
  argTypes: {
    modelValue: {
      control: { type: "object" },
      description:
        "v-model. Single mode: the input text (string). Multiple mode: the array of selected entity objects.",
    },
    search: {
      control: false,
      description:
        "Called with the current query (after `delay`) and returns a Promise of suggestions. Results that arrive out of order are discarded.",
    },
    optionLabel: {
      control: { type: "text" },
      description:
        "Key, or function, giving the text shown in the input and on the option row. Default `name`.",
    },
    optionSecondary: {
      control: { type: "text" },
      description:
        "Key, or function, giving a dimmed secondary line on the default option row.",
    },
    dataKey: {
      control: { type: "text" },
      description:
        "Key identifying an entity, so selections stay matched when results are refreshed. Without it, objects are compared by reference.",
    },
    optionDisabled: {
      control: { type: "text" },
      description:
        "Key, or function, marking an option as not selectable. Default `disabled`.",
    },
    multiple: {
      control: { type: "boolean" },
      description:
        "Selects several entities. The model becomes an array, the typed query stays internal, and a live region announces the selection count.",
    },
    keepOpenOnSelect: {
      control: { type: "boolean" },
      description:
        "Multiple mode: reopens the suggestions after each pick (except when the pick came from Tab).",
    },
    clearOnHide: {
      control: { type: "boolean" },
      description:
        "Multiple mode: clears the typed query once the suggestions close (clicking away, Escape, Tab). Picks that `keepOpenOnSelect` reopens keep the query.",
    },
    scrollHeight: {
      control: { type: "text" },
      description:
        "Maximum height of the suggestions list before it scrolls, as a CSS length. Default `14rem`.",
    },
    minChars: {
      control: { type: "number" },
      description:
        "Minimum characters before `search` runs. 0 (default) also searches on focus.",
    },
    delay: {
      control: { type: "number" },
      description:
        "Debounce before `search` runs, in milliseconds. Default 500.",
    },
    label: {
      control: { type: "text" },
      description: "Label rendered above the field, linked to `inputId`.",
    },
    helpText: {
      control: { type: "text" },
      description: "Help text under the label. The `help` slot overrides it.",
    },
    leftIcon: {
      control: { type: "text" },
      description: "Icon class shown inside the input, on the left.",
    },
    placeholder: {
      control: { type: "text" },
      description: "Placeholder of the empty input.",
    },
    invalid: {
      control: { type: "boolean" },
      description: "Shows the invalid state, and `errorText` when given.",
    },
    errorText: {
      control: { type: "text" },
      description: "Error message shown under the field while `invalid`.",
    },
    readOnly: {
      control: { type: "boolean" },
      description:
        "Makes the input read-only: no search runs and selections cannot change.",
    },
    name: {
      control: { type: "text" },
      description: "Form name of the input.",
    },
    inputId: {
      control: { type: "text" },
      description: "Id of the input, used by the label.",
    },
    inputTestid: {
      control: { type: "text" },
      description: "`data-testid` applied to the inner input.",
    },
    onSelect: {
      description:
        "`select`: emitted with the whole picked entity (in multiple mode, when it is added).",
    },
    onUnselect: {
      description:
        "`unselect`: multiple mode, emitted with the entity removed from the selection.",
    },
  },
  args: {
    label: "Job",
    placeholder: "Search jobs",
    inputId: "story-entity-autocomplete",
    optionLabel: "name",
    optionSecondary: "group",
    dataKey: "uuid",
    optionDisabled: "archived",
    delay: 0,
  },
};

export default meta;

type Story = StoryObj<typeof PtEntityAutoComplete>;

/** Single selection: the model is the input text, `select` hands back the whole entity. */
export const Default: Story = {
  render: (args) => ({
    components: { PtEntityAutoComplete },
    setup() {
      const value = ref("");
      const picked = ref<EntitySuggestion | null>(null);
      return { args, value, picked, searchJobs };
    },
    template: `<div>
      <PtEntityAutoComplete v-bind="args" v-model="value" :search="searchJobs" @select="picked = $event" />
      <p>Picked entity: {{ picked ? JSON.stringify(picked) : "none" }}</p>
    </div>`,
  }),
};

/** Help text, a left icon and a minimum query length before searching. */
export const HelpIconAndMinChars: Story = {
  name: "Help text, icon and min chars",
  render: Default.render,
  args: {
    helpText: "Type at least 2 characters.",
    leftIcon: "pi pi-search",
    minChars: 2,
  },
};

/** Content shown when a search returns nothing, plus header and footer slots. */
export const EmptyHeaderAndFooterSlots: Story = {
  name: "Empty, header and footer slots",
  render: (args) => ({
    components: { PtEntityAutoComplete },
    setup() {
      const value = ref("");
      return { args, value, searchJobs };
    },
    template: `<PtEntityAutoComplete v-bind="args" v-model="value" :search="searchJobs">
      <template #header><div>Matching jobs</div></template>
      <template #empty="{ query }"><div>No job matches "{{ query }}".</div></template>
      <template #footer><div>Archived jobs are listed but cannot be picked.</div></template>
    </PtEntityAutoComplete>`,
  }),
};

/** Invalid state with an error message. */
export const Invalid: Story = {
  render: Default.render,
  args: {
    invalid: true,
    errorText: "Pick an existing job.",
  },
};

/** Read-only: no search runs. */
export const ReadOnly: Story = {
  name: "Read only",
  render: (args) => ({
    components: { PtEntityAutoComplete },
    setup() {
      const value = ref("Deploy release");
      return { args, value, searchJobs };
    },
    template: `<PtEntityAutoComplete v-bind="args" v-model="value" :search="searchJobs" />`,
  }),
  args: {
    readOnly: true,
  },
};

/**
 * Multiple selection with the `option` and `selected-items` slots. The option slot
 * gets `selected`, `toggle` and `query`; the selected-items slot gets `items`,
 * `label` and `remove`.
 */
const renderMultiple: Story["render"] = (args) => ({
  components: { PtEntityAutoComplete },
  setup() {
    const value = ref<EntitySuggestion[]>([]);
    return { args, value, searchJobs };
  },
  template: `<PtEntityAutoComplete v-bind="args" v-model="value" :search="searchJobs">
    <template #option="{ option, selected, toggle }">
      <label @click.stop>
        <input type="checkbox" :checked="selected" :disabled="option.archived" @change="toggle" />
        {{ option.name }}
      </label>
    </template>
    <template #selected-items="{ items, label, remove }">
      <ul>
        <li v-for="item in items" :key="item.uuid">
          {{ label(item) }} <button type="button" @click="remove(item)">Remove</button>
        </li>
      </ul>
    </template>
  </PtEntityAutoComplete>`,
});

export const Multiple: Story = {
  render: renderMultiple,
  args: {
    label: "Jobs",
    multiple: true,
  },
};

/** Multiple selection that reopens the suggestions after each pick. */
export const MultipleKeepOpen: Story = {
  name: "Multiple, keep open on select",
  render: renderMultiple,
  args: {
    label: "Jobs",
    multiple: true,
    keepOpenOnSelect: true,
  },
};

/** Multiple selection that keeps the query while picking and clears it once the suggestions close. */
export const MultipleClearOnHide: Story = {
  name: "Multiple, clear on hide",
  render: renderMultiple,
  args: {
    label: "Jobs",
    multiple: true,
    keepOpenOnSelect: true,
    clearOnHide: true,
  },
};
