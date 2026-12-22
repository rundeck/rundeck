<template>
  <div
    v-if="entryOutputs && entryOutputs.length > 0"
    class="execution-log__node-chunk"
    data-testid="log-node-chunk"
  >
    <DynamicScroller
      :key="nodeChunkKey"
      ref="scroller"
      :items="entryOutputs"
      :min-item-size="2"
      class="scroller execution-log__chunk"
      key-field="lineNumber"
      data-testid="log-node-chunk-scroller"
    >
      <template #default="{ item, index, active }">
        <DynamicScrollerItem
          :item="item"
          :data-index="index"
          :active="active"
          :size-dependencies="[item.log, item.logHtml]"
          :emit-resize="emitResize"
          @resize="scrollToLine()"
        >
          <LogEntryFlex
            :key="index"
            :event-bus="eventBus"
            :title="entryTitle(item)"
            :selected="selectedLine === index + 1"
            :config="opts"
            :prev-entry="index > 0 ? entryOutputs[index - 1] : null"
            :log-entry="item"
            @line-select="onSelectLine"
          />
        </DynamicScrollerItem>
      </template>
    </DynamicScroller>
  </div>
</template>

<script lang="ts">
import { defineComponent } from "vue";
import type { PropType } from "vue";
import { DynamicScroller, DynamicScrollerItem } from "vue-virtual-scroller";
import { ExecutionOutputEntry } from "../../stores/ExecutionOutput";
import LogEntryFlex from "./logEntryFlex.vue";
import { EventBus } from "../../utilities/vueEventBus";
import { LogBuilder } from "./logBuilder";

/** Non-reactive pin bookkeeping stored on the component instance. */
type PinState = { _pinToken?: number; _pinFrame?: number };

export default defineComponent({
  name: "LogNodeChunk",
  components: {
    LogEntryFlex,
    DynamicScroller,
    DynamicScrollerItem,
  },
  props: {
    eventBus: {
      type: Object as PropType<typeof EventBus>,
      required: false,
    },
    selectedLine: {
      type: Number,
      default: undefined,
    },
    node: {
      type: String,
      default: "",
    },
    stepCtx: {
      type: String,
      required: false,
    },
    nodeIcon: {
      type: Boolean,
      required: false,
    },
    maxLine: {
      type: Number,
      default: 2000,
    },
    command: {
      type: Boolean,
      default: false,
    },
    time: {
      type: Boolean,
      default: false,
    },
    gutter: {
      type: Boolean,
      default: false,
    },
    lineWrap: {
      type: Boolean,
      default: false,
    },
    entries: {
      type: Array as PropType<ExecutionOutputEntry[]>,
      required: false,
    },
    jumpToLine: {
      type: Number,
      default: 0,
    },
    jumped: {
      type: Boolean,
      default: false,
    },
    follow: {
      type: Boolean,
      default: false,
    },
  },
  emits: ["line-select", "jumped", "follow-change"],
  data() {
    return {
      emitResize: true as boolean,
      scrollListenerAdded: false,
      prevScrollTop: undefined as number | undefined,
    };
  },
  watch: {
    entries(newEntries: ExecutionOutputEntry[] | undefined) {
      if (!this.follow || !newEntries || newEntries.length === 0) return;
      this.pinToBottom();
    },
    follow(newVal: boolean) {
      // Scroll to bottom when follow is re-enabled, even if no new entries
      // have arrived since the last update. Turning it off cancels a pin
      // that is still waiting on row measurement.
      if (newVal) {
        this.pinToBottom();
      } else {
        this.stopPinning();
      }
    },
  },
  computed: {
    opts() {
      return {
        ...LogBuilder.DefaultOpts(),
        node: this.node,
        stepCtx: this.stepCtx,
        nodeIcon: this.nodeIcon,
        maxLines: 20000,
        command: {
          visible: this.command,
        },
        time: {
          visible: this.time,
        },
        gutter: {
          visible: this.gutter,
        },
        content: {
          lineWrap: this.lineWrap,
        },
      };
    },
    entryOutputs() {
      return this.entries
        ? this.entries.map((entry, index) => {
            return this.buildEntry(entry, index);
          })
        : [];
    },
    nodeChunkKey() {
      return `key-${this.nodeIcon}-${this.command}-${this.time}-${this.gutter}-${this.lineWrap}`;
    },
  },
  mounted() {
    if (this.jumpToLine && !this.jumped) {
      this.$emit("line-select", this.jumpToLine);
      this.$emit("jumped");
    }
    this._tryAttachScrollListener();
  },
  updated() {
    // The DynamicScroller is inside a v-if, so it may not exist at mounted().
    // Re-try attaching the listener on every update until it succeeds.
    this._tryAttachScrollListener();
  },
  beforeUnmount() {
    this.stopPinning();
    const scrollerEl = (
      this.$refs.scroller as { $el?: HTMLElement } | undefined
    )?.$el;
    if (scrollerEl) {
      scrollerEl.removeEventListener("scroll", this.onScrollerScroll);
    }
    this.scrollListenerAdded = false;
  },
  methods: {
    entryTitle(newEntry: ExecutionOutputEntry) {
      return `#${newEntry.lineNumber} ${newEntry.absoluteTime || newEntry.time} ${this.entryPath(newEntry)}`;
    },
    entryPath(newEntry: ExecutionOutputEntry) {
      if (!newEntry.renderedStep) {
        return "";
      }
      const stepString = newEntry.renderedStep.map((s) => {
        if (!s) {
          return "..";
        }
        return `${s.stepNumber}${s.label}`;
      });
      return stepString.join(" / ");
    },
    entryStepLabel(newEntry: ExecutionOutputEntry) {
      if (!newEntry.renderedStep) {
        return "";
      }

      const lastStep = newEntry.renderedStep[newEntry.renderedStep.length - 1];
      return lastStep
        ? `${lastStep.stepNumber}${lastStep.label}`
        : newEntry.stepctx;
    },
    entryStepType(newEntry: ExecutionOutputEntry) {
      if (!newEntry.renderedStep) {
        return "";
      }

      const lastStep = newEntry.renderedStep[newEntry.renderedStep.length - 1];
      return lastStep ? lastStep.type : "";
    },
    buildEntry(entry: ExecutionOutputEntry, index: number) {
      const newEntry: ExecutionOutputEntry = {
        executionOutput: entry.executionOutput,
        meta: entry.meta,
        log: entry.log,
        logHtml: entry.logHtml,
        time: entry.time,
        absoluteTime: entry.absoluteTime,
        level: entry.level,
        stepLabel: this.entryStepLabel(entry),
        path: this.entryPath(entry),
        stepType: this.entryStepType(entry),
        lineNumber: index + 1,
        node: entry.node,
        selected: this.selectedLine === index + 1,
      };
      return newEntry;
    },
    _tryAttachScrollListener() {
      if (this.scrollListenerAdded) return;
      const scrollerEl = (
        this.$refs.scroller as { $el?: HTMLElement } | undefined
      )?.$el;
      if (scrollerEl) {
        scrollerEl.addEventListener("scroll", this.onScrollerScroll);
        this.scrollListenerAdded = true;
      }
    },
    onSelectLine(index: number) {
      this.$emit("line-select", index);
    },
    onScrollerScroll(ev: Event) {
      const el = ev.target as HTMLElement;
      const prevScrollTop = this.prevScrollTop;
      const currentScrollTop = el.scrollTop;
      this.prevScrollTop = currentScrollTop;

      if (prevScrollTop === undefined) return;

      const scrollingUp = currentScrollTop < prevScrollTop;
      const atBottom =
        currentScrollTop + el.clientHeight >= el.scrollHeight - 10;

      // Disable follow when the user scrolls UP (not from pinToBottom,
      // which increases scrollTop).
      if (scrollingUp && this.follow) {
        this.$emit("follow-change", false);
        return;
      }
      // Re-enable follow when the user scrolls back to the bottom.
      // logViewer.vue only honors this in node view (onNodeFollowChange).
      //
      // `el.scrollHeight` comes from DynamicScroller's virtualized layout,
      // which estimates any not-yet-measured item as `min-item-size` (2px).
      // On a large, actively-streaming log most of the trailing entries are
      // still unmeasured, so scrollHeight is understated and `atBottom` can
      // fire while the user is nowhere near the real end. Only trust it once
      // the last entry has actually been measured.
      if (atBottom && !this.follow && this._isLastEntryMeasured()) {
        this.$emit("follow-change", true);
      }
    },
    _isLastEntryMeasured(): boolean {
      const entries = this.entryOutputs;
      if (entries.length === 0) return true;
      const scroller = this.$refs.scroller as
        | {
            getItemSize?: (entry: ExecutionOutputEntry) => number | undefined;
          }
        | undefined;
      const lastEntry = entries[entries.length - 1];
      return !!scroller?.getItemSize?.(lastEntry);
    },
    /**
     * Pin the viewport to the tail while Follow is on.
     * Rows start at min-item-size, so the reported scrollHeight is too
     * small for one assignment to leave the top of the log. Repeat after
     * layout until every visible row has a real size. A pin already in
     * flight stops as soon as Follow is turned off.
     */
    pinToBottom() {
      if (!this.follow) {
        this.stopPinning();
        return;
      }
      this.cancelPinFrame();
      const token = ((this as unknown as PinState)._pinToken || 0) + 1;
      (this as unknown as PinState)._pinToken = token;
      this.$nextTick(() => {
        this.pinAfterLayout(token);
      });
    },
    /**
     * Drop a pin scheduled by pinToBottom. Later frames see the token change
     * and leave scrollTop alone.
     */
    stopPinning() {
      (this as unknown as PinState)._pinToken =
        ((this as unknown as PinState)._pinToken || 0) + 1;
      this.cancelPinFrame();
    },
    cancelPinFrame() {
      const frame = (this as unknown as PinState)._pinFrame;
      if (!frame) {
        return;
      }
      cancelAnimationFrame(frame);
      (this as unknown as PinState)._pinFrame = 0;
    },
    pinAfterLayout(token: number) {
      if (!this.isPinCurrent(token)) {
        return;
      }
      // Overshoot: the height is still the unmeasured estimate on this frame.
      this.scrollToTail();
      const step = () => {
        if (!this.isPinCurrent(token)) {
          return;
        }
        this.scrollToTail();
        (this as unknown as PinState)._pinFrame = requestAnimationFrame(() => {
          if (!this.isPinCurrent(token)) {
            return;
          }
          this.scrollToTail();
          if (this._tailMeasured()) {
            return;
          }
          (this as unknown as PinState)._pinFrame = requestAnimationFrame(step);
        });
      };
      (this as unknown as PinState)._pinFrame = requestAnimationFrame(step);
    },
    isPinCurrent(token: number) {
      return !!this.follow && (this as unknown as PinState)._pinToken === token;
    },
    /**
     * True once DynamicScroller has a real size for every visible row.
     * Until then scrollHeight is only the min-item-size estimate.
     */
    _tailMeasured(): boolean {
      const scroller = this.$refs.scroller as
        { $_undefinedSizes?: number } | undefined;
      if (!scroller || typeof scroller.$_undefinedSizes !== "number") {
        return this._isLastEntryMeasured();
      }
      return scroller.$_undefinedSizes === 0;
    },
    scrollToTail() {
      const el = (this.$refs.scroller as { $el?: HTMLElement } | undefined)
        ?.$el;
      if (!el) {
        return;
      }
      el.scrollTop = el.scrollHeight + 5000;
    },
    scrollToLine() {
      this.pinToBottom();
    },
  },
});
</script>

<style scoped>
@import "~vue-virtual-scroller/dist/vue-virtual-scroller.css";
.scroller {
  height: 100%;
}
</style>
