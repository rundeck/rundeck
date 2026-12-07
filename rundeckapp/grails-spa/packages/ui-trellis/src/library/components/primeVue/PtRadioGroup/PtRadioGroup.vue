<template>
  <div
    class="pt-radio-group"
    :class="{ 'pt-radio-group--medium': size === 'medium' }"
    role="radiogroup"
    data-testid="pt-radio-group"
    :aria-labelledby="legendId"
    :aria-invalid="invalid || undefined"
  >
    <span
      :id="legendId"
      class="pt-radio-group__legend"
      :class="{ 'pt-radio-group__legend--hidden': hideLegend }"
      data-testid="pt-radio-group-legend"
    >
      {{ legend }}
    </span>
    <div
      v-for="(option, index) in options"
      :key="`${baseId}-${index}`"
      class="pt-radio-group__item"
      :class="{
        'pt-radio-group__item--disabled': disabled || isOptionDisabled(option),
      }"
      data-testid="pt-radio-group-item"
    >
      <span class="pt-radio-group__control">
        <RadioButton
          :model-value="modelValue"
          :input-id="`${baseId}-${index}`"
          :name="name || baseId"
          :value="getValue(option)"
          :disabled="disabled || isOptionDisabled(option)"
          :invalid="invalid"
          :data-testid="`pt-radio-group-radio-${index}`"
          @update:model-value="onUpdateModelValue"
        />
      </span>
      <label
        class="pt-radio-group__label"
        :for="`${baseId}-${index}`"
        data-testid="pt-radio-group-label"
      >
        {{ getLabel(option) }}
      </label>
    </div>
  </div>
</template>

<script lang="ts">
import { defineComponent, useId, type PropType } from "vue";
import RadioButton from "primevue/radiobutton";

/** A labelled group of radio buttons; the whole group is one tab stop. */
export default defineComponent({
  name: "PtRadioGroup",
  components: { RadioButton },
  props: {
    /** The selected option's value (v-model). */
    modelValue: {
      type: [String, Number, Boolean, Object] as PropType<any>,
      default: undefined,
    },
    /** Options to choose from; simple values or objects. */
    options: {
      type: Array as PropType<any[]>,
      required: true,
    },
    /** Property name or getter for an option's label. */
    optionLabel: {
      type: [String, Function] as PropType<string | ((option: any) => string)>,
      default: "label",
    },
    /** Property name or getter for an option's value. */
    optionValue: {
      type: [String, Function] as PropType<string | ((option: any) => any)>,
      default: "value",
    },
    /** Property name or getter for an option's disabled flag. */
    optionDisabled: {
      type: [String, Function] as PropType<string | ((option: any) => boolean)>,
      default: "disabled",
    },
    /** Text that names the group (its accessible name), shown above the options. */
    legend: {
      type: String,
      required: true,
    },
    /** Hides the legend visually while keeping it as the group's accessible name. */
    hideLegend: {
      type: Boolean,
      default: false,
    },
    /** Native name shared by the radios; generated when omitted. */
    name: {
      type: String,
      default: undefined,
    },
    disabled: {
      type: Boolean,
      default: false,
    },
    invalid: {
      type: Boolean,
      default: false,
    },
    /** Control size: `default` is a 16px circle, `medium` a 20px circle with larger text. */
    size: {
      type: String as PropType<"default" | "medium">,
      default: "default",
      validator: (value: string) => ["default", "medium"].includes(value),
    },
  },
  emits: ["update:modelValue", "change"],
  setup() {
    return { baseId: `pt-radio-group-${useId()}` };
  },
  computed: {
    legendId(): string {
      return `${this.baseId}-legend`;
    },
  },
  methods: {
    resolve(option: any, field: string | ((option: any) => any)) {
      if (typeof field === "function") return field(option);
      return option !== null && typeof option === "object"
        ? option[field]
        : undefined;
    },
    getLabel(option: any): string {
      const label = this.resolve(option, this.optionLabel);
      return String(label ?? option);
    },
    getValue(option: any): any {
      const value = this.resolve(option, this.optionValue);
      return value === undefined ? option : value;
    },
    isOptionDisabled(option: any): boolean {
      return !!this.resolve(option, this.optionDisabled);
    },
    onUpdateModelValue(value: any) {
      this.$emit("update:modelValue", value);
      this.$emit("change", value);
    },
  },
});
</script>

<style scoped lang="scss">
// Per the Figma "Radio / Group" spec (RDDS 1.0, node 5484:7084).
// Sizes are plain px on purpose: the rem-based size tokens resolve against
// the app's 10px root font size and would shrink the control.
.pt-radio-group {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-family: Inter, var(--fonts-body2);
  font-size: 14px;
  line-height: 21px;
  color: var(--colors-gray-800);

  --p-radiobutton-width: 16px;
  --p-radiobutton-height: 16px;
  --p-radiobutton-icon-size: 6px;
  --p-radiobutton-background: var(--colors-white);
  --p-radiobutton-border-color: var(--colors-gray-600);
  --p-radiobutton-hover-border-color: var(--colors-gray-600);
  --p-radiobutton-checked-background: var(--colors-blue-600);
  --p-radiobutton-checked-border-color: var(--colors-blue-600);
  --p-radiobutton-checked-hover-background: var(--colors-blue-600);
  --p-radiobutton-checked-hover-border-color: var(--colors-blue-600);
  --p-radiobutton-icon-checked-color: var(--colors-white);
  --p-radiobutton-icon-checked-hover-color: var(--colors-white);
  --p-radiobutton-focus-border-color: var(--colors-blue-500);
  --p-radiobutton-checked-focus-border-color: var(--colors-blue-500);
  --p-radiobutton-focus-ring-shadow: 0 0 0 2.8px var(--colors-blue-100);
  --p-radiobutton-invalid-border-color: var(--colors-red-500);
  --p-radiobutton-disabled-background: var(--colors-gray-400);
  --p-radiobutton-checked-disabled-border-color: var(--colors-gray-400);
  --p-radiobutton-icon-disabled-color: var(--colors-gray-600);
  --pt-radio-unchecked-disabled-background: var(--colors-gray-150);
  --pt-radio-unchecked-disabled-border-color: var(--colors-gray-300);

  &--medium {
    font-size: 16px;
    line-height: 24px;

    --p-radiobutton-width: 20px;
    --p-radiobutton-height: 20px;
    --p-radiobutton-icon-size: 8px;
  }

  &__legend--hidden {
    position: absolute;
    width: 1px;
    height: 1px;
    padding: 0;
    margin: -1px;
    overflow: hidden;
    clip: rect(0, 0, 0, 0);
    white-space: nowrap;
    border: 0;
  }

  // Rows are 24px (28px at medium); the control keeps its own slot so it
  // stays level with the first line when a label wraps.
  &__item {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    padding: 2px 0 1px;
  }

  &--medium &__item {
    padding: 2px 0;
  }

  // Whole-pixel offsets from the top of the slot (Figma: 3px / 2px). Centring
  // a 16px circle in the 21px slot lands it on a half pixel, which rasterises
  // the border and the dot unevenly and makes the dot look off-centre.
  &__control {
    display: flex;
    flex: 0 0 auto;
    align-items: flex-start;
    box-sizing: border-box;
    height: 21px;
    padding-top: 3px;
  }

  &--medium &__control {
    height: 24px;
    padding-top: 2px;
  }

  // Never let the row squeeze the control out of its circle.
  &__control :deep(.p-radiobutton),
  &__control :deep(.p-radiobutton-box) {
    flex: 0 0 auto;
    width: var(--p-radiobutton-width);
    min-width: var(--p-radiobutton-width);
    height: var(--p-radiobutton-height);
    border-radius: 50%;
  }

  &__control :deep(.p-radiobutton.p-disabled:not(.p-radiobutton-checked)) {
    .p-radiobutton-box {
      background: var(--pt-radio-unchecked-disabled-background);
      border-color: var(--pt-radio-unchecked-disabled-border-color);
    }
  }

  &__label {
    margin: 0;
    font-weight: var(--fontWeights-regular);
    cursor: pointer;
  }

  &__item--disabled &__label {
    color: var(--colors-gray-500);
    cursor: default;
  }
}

*[data-color-theme="dark"] .pt-radio-group {
  color: var(--white, #fff);

  --p-radiobutton-background: var(--grey-800);
  --p-radiobutton-border-color: var(--grey-300);
  --p-radiobutton-hover-border-color: var(--white, #fff);
  --p-radiobutton-invalid-border-color: var(--colors-red-400);
  --p-radiobutton-disabled-background: var(--grey-700);
  --p-radiobutton-checked-disabled-border-color: var(--grey-500);
  --p-radiobutton-icon-disabled-color: var(--grey-300);
  --pt-radio-unchecked-disabled-background: var(--grey-700);
  --pt-radio-unchecked-disabled-border-color: var(--grey-500);

  .pt-radio-group__legend,
  .pt-radio-group__label {
    color: var(--white, #fff);
  }

  .pt-radio-group__item--disabled .pt-radio-group__label {
    color: var(--grey-400);
  }
}
</style>
