<template>
  <div class="activity-list">
    <section class="section-space-bottom spacing-x">
      <span
        v-if="
          legacyUi && pagination.total > 0 && pagination.total > pagination.max
        "
        class="text-muted"
        data-testid="page-info"
      >
        {{ pagination.offset + 1 }}
        -
        <span v-if="!loading">
          {{ pagination.offset + reports.length }}
        </span>
        <span v-else class="text-muted">
          <i class="fas fa-spinner fa-pulse"></i>
        </span>
        {{ $t("pagination.of") }}
      </span>

      <a :href="activityHref" class="link-quiet" data-testid="summary-count">
        <span
          v-if="pagination.total >= 0"
          class="summary-count"
          :class="{
            'text-strong': pagination.total < 1,
            'text-info': pagination.total > 0,
          }"
        >
          {{ pagination.total }}
        </span>
        <span v-else-if="!loadError" class="text-muted">
          <i class="fas fa-spinner fa-pulse"></i>
        </span>
        {{ $t("execution", pagination.total > 0 ? pagination.total : 0) }}
      </a>

      <activity-filter
        v-if="showFilters"
        v-model="query"
        :event-bus="eventBus"
        :opts="filterOpts"
        data-testid="activity-list-filter-button"
      ></activity-filter>

      <div class="pull-right">
        <span v-if="runningOpts.allowAutoRefresh" class="pr-2">
          <input
            id="auto-refresh"
            v-model="autorefresh"
            type="checkbox"
            data-testid="auto-refresh-checkbox"
          />

          <label for="auto-refresh" class="pr-2">{{
            $t("Auto refresh")
          }}</label>
        </span>
        <!-- bulk edit controls -->
        <span
          v-if="auth.deleteExec && pagination.total > 0 && showBulkDelete"
          class="spacing-x"
        >
          <span v-if="bulkEditMode">
            <span>
              {{ $t("bulk.selected.count") }}
              <strong>{{ bulkSelectedIds.length }}</strong>
            </span>
            <span class="btn btn-default btn-xs" @click="bulkEditSelectAll">
              {{ $t("select.all") }}
            </span>
            <span
              class="btn btn-default btn-xs"
              @click="showBulkEditCleanSelections = true"
            >
              {{ $t("select.none") }}
            </span>

            <btn
              size="xs"
              type="danger"
              class="btn-fill"
              :disabled="bulkSelectedIds.length < 1"
              data-testid="delete-selected-executions"
              @click="showBulkEditConfirm = true"
            >
              {{ $t("delete.selected.executions") }}
            </btn>
            <span class="btn btn-default btn-xs" @click="bulkEditMode = false">
              {{ $t("cancel.bulk.delete") }}
            </span>
          </span>

          <btn
            v-if="auth.deleteExec && !bulkEditMode"
            size="xs"
            type="default"
            data-testid="activity-list-bulk-delete"
            @click="bulkEditMode = true"
          >
            {{ $t("bulk.delete") }}
          </btn>
        </span>
      </div>
    </section>

    <!-- Bulk edit modals -->
    <modal
      id="cleanselections"
      v-model="showBulkEditCleanSelections"
      :title="$t('Clear bulk selection')"
      append-to-body
    >
      <i18n-t keypath="clearselected.confirm.text" tag="p">
        <strong>{{ bulkSelectedIds.length }}</strong>
      </i18n-t>

      <template #footer>
        <div>
          <btn data-dismiss="modal" @click="showBulkEditCleanSelections = false"
            >{{ $t("cancel") }}
          </btn>
          <button
            type="submit"
            class="btn btn-default"
            data-dismiss="modal"
            @click="bulkEditDeselectAll"
          >
            {{ $t("Only shown executions") }}
          </button>
          <button
            class="btn btn-danger"
            data-dismiss="modal"
            @click="bulkEditDeselectAllPages"
          >
            {{ $t("all") }}
          </button>
        </div>
      </template>
    </modal>

    <modal
      id="bulkexecdelete"
      ref="bulkexecdeleteresult"
      v-model="showBulkEditConfirm"
      :title="$t('Bulk Delete Executions')"
      append-to-body
    >
      <i18n-t keypath="delete.confirm.text" tag="p">
        <strong>{{ bulkSelectedIds.length }}</strong>
        <span>{{ $t("execution", bulkSelectedIds.length) }}</span>
      </i18n-t>

      <template #footer>
        <div>
          <btn @click="showBulkEditConfirm = false">
            {{ $t("cancel") }}
          </btn>
          <btn
            type="danger"
            data-dismiss="modal"
            data-testid="confirm-delete"
            @click="performBulkDelete"
          >
            {{ $t("Delete Selected") }}
          </btn>
        </div>
      </template>
    </modal>

    <modal
      id="bulkexecdeleteresult"
      v-model="showBulkEditResults"
      :title="$t('Bulk Delete Executions: Results')"
      append-to-body
    >
      <div v-if="bulkEditProgress">
        <em>
          <b class="glyphicon glyphicon-time text-info"></b>
          {{ $t("Requesting bulk delete, please wait.") }}
        </em>
      </div>
      <div v-if="!bulkEditProgress">
        <p
          v-if="bulkEditResults && bulkEditResults.requestCount > 0"
          class="text-info"
        >
          <i18n-t keypath="bulkresult.attempted.text" tag="p">
            <strong>{{ bulkEditResults.requestCount }}</strong>
          </i18n-t>
        </p>
        <p
          v-if="bulkEditResults && bulkEditResults.successCount > 0"
          class="text-success"
        >
          <i18n-t keypath="bulkresult.success.text" tag="p">
            <strong>{{ bulkEditResults.successCount }}</strong>
          </i18n-t>
        </p>
        <p
          v-if="bulkEditResults && bulkEditResults.failedCount > 0"
          class="text-warning"
        >
          <i18n-t keypath="bulkresult.failed.text" tag="p">
            <strong>{{ bulkEditResults.failedCount }}</strong>
          </i18n-t>
        </p>
        <div
          v-if="
            bulkEditResults &&
            bulkEditResults.failures &&
            bulkEditResults.failures.length > 0
          "
        >
          <ul v-for="(message, ndx) in bulkEditResults.failures" :key="ndx">
            <li>{{ message }}</li>
          </ul>
        </div>

        <div v-if="bulkEditError">
          <p class="text-danger">{{ bulkEditError }}</p>
        </div>
      </div>
      <template #footer>
        <div>
          <btn @click="showBulkEditResults = false">{{ $t("close") }}</btn>
        </div>
      </template>
    </modal>
    <div v-if="legacyUi" class="card-content-full-width">
      <table
        class="table table-hover table-condensed activity-list-table"
        data-testid="activity-list-legacy-table"
      >
        <tbody
          v-if="running && running.executions && running.executions.length > 0"
          class="running-executions"
          data-testid="activity-list-running-rows"
        >
          <tr
            v-for="exec in running.executions"
            :key="exec.id"
            class="execution link activity_row autoclickable"
            :class="{ nowrunning: !exec.dateCompleted, [exec.status]: true }"
            @click="autoBulkEdit(exec)"
            @click.middle="middleClickRow(exec)"
          >
            <!-- #{{exec.id}} -->

            <td v-if="bulkEditMode" class="eventicon">
              <input
                v-model="bulkSelectedIds"
                type="checkbox"
                name="bulk_edit"
                :value="exec.id"
                :disabled="
                  exec.status === 'running' ||
                  exec.status === 'scheduled' ||
                  exec.status === 'queued'
                "
                class="_defaultInput"
                data-testid="bulk-delete-checkbox"
              />
            </td>
            <td class="eventicon" :title="executionState(exec.status)">
              <b
                v-if="exec.status === 'running'"
                class="fas fa-circle-notch fa-spin text-info"
              ></b>
              <b
                v-else-if="exec.status === 'scheduled'"
                class="fas fa-clock text-muted"
              ></b>
              <b
                v-else-if="exec.status === 'queued'"
                class="fas fa-layer-group text-muted"
              ></b>
              <b
                v-else
                class="exec-status icon"
                :data-execstate="executionStateCss(exec.status)"
                :data-statusstring="exec.status"
              ></b>
            </td>
            <td
              v-tooltip.bottom="runningStatusTooltip(exec)"
              class="right date"
            >
              <span
                v-if="exec.dateStarted && exec.dateStarted.date"
                class="spacing-x-2"
              >
                <i class=" ">
                  {{ momentJobFormatDate(exec.dateStarted.date) }}
                </i>
                <i
                  v-if="isRecentCalendarDate(exec.dateStarted.date)"
                  class="timerel text-muted"
                >
                  {{ momentCalendarFormat(exec.dateStarted.date) }}
                </i>
                <i v-else class="timerel text-muted">
                  {{ momentFromNow(exec.dateStarted.date) }}
                </i>
              </span>
            </td>
            <td
              v-tooltip="runningStatusTooltip(exec)"
              class="dateStarted date"
              colspan="2"
            >
              <progress-bar
                v-if="exec.status === 'scheduled'"
                :model-value="100"
                striped
                type="default"
                label
                :label-text="
                  exec.dateStarted && exec.dateStarted.date
                    ? $t('job.execution.starting.0', [
                        runningStartedDisplay(exec.dateStarted.date),
                      ])
                    : ''
                "
              ></progress-bar>
              <progress-bar
                v-else-if="exec.status === 'queued'"
                :model-value="100"
                striped
                type="default"
                label
                :label-text="$t('job.execution.queued')"
              ></progress-bar>
              <progress-bar
                v-else-if="exec.job && exec.job.averageDuration"
                :model-value="jobDurationPercentage(exec)"
                striped
                active
                type="info"
                label
                min-width
              ></progress-bar>
              <progress-bar
                v-else-if="exec.dateStarted && exec.dateStarted.date"
                :model-value="100"
                striped
                active
                type="info"
                label
                :label-text="$t('running')"
              ></progress-bar>
            </td>
            <td class="user text-right" style="white-space: nowrap">
              <em>{{ $t("by") }}</em>
              {{ exec.user }}
            </td>

            <td
              v-if="exec.job"
              v-tooltip="
                purify(
                  exec.job.group ? exec.job.group + '/' + exec.job.name : '',
                )
              "
              class="eventtitle job"
            >
              {{ exec.job.name }}
            </td>

            <td v-if="exec.job" class="activity-list__eventargs">
              <span
                v-if="exec.job.options"
                class="activity-list__eventargs-string"
              >
                <span v-for="(value, key) in exec.job.options" :key="key">
                  <span class="optkey">{{ key }}</span>
                  <code class="optvalue">{{ value }}</code>
                </span>
              </span>
            </td>

            <td v-if="!exec.job" class="eventtitle adhoc" colspan="2">
              {{ exec.description }}
            </td>

            <td class="text-right">
              <a
                class="link-quiet"
                title="View execution output"
                :href="exec.permalink"
                data-testid="execution-link"
                >#{{ exec.id }}</a
              >
            </td>
          </tr>
        </tbody>
        <tbody
          v-if="sincecount > 0"
          class="since-count-data autoclickable"
          data-testid="since-count-data"
          @click="reload"
        >
          <tr>
            <td colspan="8" class="text-center">
              {{ $t("info.newexecutions.since.0", sincecount) }}
            </td>
          </tr>
        </tbody>
        <tbody
          v-if="legacyUi && reports.length > 0"
          class="history-executions"
          data-testid="activity-list-history-rows"
        >
          <tr
            v-for="rpt in reports"
            :key="rpt.id"
            class="link activity_row autoclickable"
            :class="[
              `ali-${rpt.id}`,
              {
                succeed: rpt.status === 'succeeded',
                fail: rpt.status === 'failed',
                missed: rpt.status === 'missed',
                highlight: highlightExecutionId == rpt.id,
                job: rpt.job,
                adhoc: !rpt.job,
              },
            ]"
            data-testid="report-row-item"
            @click="autoBulkEdit(rpt)"
            @click.middle="middleClickRow(rpt)"
          >
            <td v-if="bulkEditMode" class="eventicon">
              <input
                v-model="bulkSelectedIds"
                type="checkbox"
                name="bulk_edit"
                :value="rpt.id"
                class="_defaultInput"
                data-testid="bulk-delete-checkbox"
              />
            </td>
            <td class="eventicon" :title="reportState(rpt)">
              <b
                class="exec-status icon"
                :data-execstate="reportStateCss(rpt)"
                :data-statusstring="reportState(rpt)"
              ></b>
            </td>
            <td
              v-tooltip.bottom="{
                text:
                  rpt.dateEnded && rpt.dateEnded.date
                    ? $t(
                        rpt.status === 'missed'
                          ? 'info.missed.0.1'
                          : 'info.completed.0.1',
                        [
                          jobCompletedISOFormat(rpt.dateEnded),
                          jobCompletedFromNow(rpt.dateEnded),
                        ],
                      )
                    : '',
                viewport: `.ali-${rpt.id}`,
              }"
              class="date"
            >
              <span
                v-if="rpt.dateEnded && rpt.dateEnded.date"
                class="spacing-x-2"
              >
                <span class="timeabs">
                  {{ momentJobFormatDate(rpt.dateEnded.date) }}
                </span>
                <span
                  v-if="isRecentCalendarDate(rpt.dateEnded.date)"
                  class="timerel text-muted"
                >
                  {{ momentCalendarFormat(rpt.dateEnded.date) }}
                </span>
                <span v-else class="timerel text-muted">
                  {{ momentFromNow(rpt.dateEnded.date) }}
                </span>
              </span>
            </td>

            <td class="node-stats" :title="$t('0.total', [rpt.node.total])">
              <span v-if="rpt.node.failed > 0"
                >{{ rpt.node.failed }} {{ $t("failed") }}</span
              >
              <span v-else-if="rpt.node.succeeded > 0"
                >{{ rpt.node.succeeded }} {{ $t("ok") }}</span
              >
            </td>
            <td class="duration text-secondary">
              <span v-if="rpt.status === 'missed'" class="duration"
                >missed</span
              >
              <span v-else class="duration">{{
                formatDurationMomentHumanize(rpt)
              }}</span>
            </td>
            <td class="user text-right" style="white-space: nowrap">
              <em>{{ $t("by") }}</em>
              {{ rpt.user }}
            </td>
            <td class="eventtitle" :class="{ job: rpt.job, adhoc: !rpt.job }">
              <span
                v-if="!rpt.jobDeleted && rpt.job"
                v-tooltip="
                  purify(
                    rpt.job.group ? rpt.job.group + '/' + rpt.job.name : '',
                  )
                "
              >
                {{
                  rpt.job.group
                    ? rpt.job.group + "/" + rpt.job.name
                    : rpt.job.name
                }}
              </span>
              <span v-else>
                {{ rpt.description }}
              </span>
              <span
                v-if="
                  query.jobIdFilter &&
                  rpt.job &&
                  query.jobIdFilter !== rpt.job.id &&
                  query.jobIdFilter !== '!null'
                "
                class="text-secondary"
              >
                <i class="fas fa-arrow-circle-right-alt"></i>
                {{ $t("Referenced") }}
              </span>

              <span v-if="rpt.jobDeleted" class="text-strong">
                {{ $t("job.has.been.deleted.0", [""]) }}
              </span>

              <span v-if="isCustomReportStatus(rpt)">
                <span class="exec-status-text custom-status">{{
                  rpt.customStatus
                }}</span>
              </span>
            </td>
            <td class="activity-list__eventargs">
              <span
                v-if="rpt.argstring"
                class="activity-list__eventargs-string"
                >{{ rpt.argstring }}</span
              >
            </td>

            <td class="text-right">
              <a class="link-quiet" :href="rpt.permalink" @click.middle.stop>
                #{{ rpt.id }}
              </a>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <button
      v-if="nextUi && sincecount > 0"
      type="button"
      class="activity-list__new-results"
      data-testid="since-count-data"
      @click="reload"
    >
      {{ $t("info.newexecutions.since.0", sincecount) }}
    </button>
    <ActivityListEaTable
      v-if="nextUi"
      :pinned-reports="runningExecutions"
      :reports="reports"
      :pagination="pagination"
      :loading="loading"
      :columns="nextUiColumns"
      :selectable="bulkEditMode"
      :selected-ids="eaSelectedIds"
      :show-toolbar="false"
      :job-id-filter="query.jobIdFilter"
      :has-active-filters="hasActiveFilters"
      :moment-job-format="momentJobFormat"
      :show-relative-date="true"
      :highlight-id="highlightExecutionId"
      :legacy-row-classes="true"
      :middle-click-opens-tab="true"
      execution-link-target="_self"
      :sortable="true"
      data-testid="activity-list-ea-table"
      @page="onEaPage"
      @row-click="autoBulkEdit"
      @clear-filters="clearFilters"
      @update:selected-ids="onEaSelection"
    />
    <div
      v-if="nextUiLoadError && nextUi"
      class="text-warning"
      data-testid="error-message"
    >
      <i class="fas fa-error"></i>
      {{ $t("error.message.0", [nextUiLoadError]) }}
    </div>
    <div v-if="legacyUi && reports.length < 1" class="loading-area">
      <span
        v-if="!loading && !loadError"
        data-testid="no-data-message"
        class="loading-text"
      >
        {{ $t("results.empty.text") }}
      </span>
      <div v-if="loading && lastDate < 0" class="loading-text">
        <i class="fas fa-spinner fa-pulse"></i>
        {{ $t("Loading...") }}
      </div>
      <div v-if="loadError" class="text-warning" data-testid="error-message">
        <i class="fas fa-error"></i>
        {{ $t("error.message.0", [loadError]) }}
      </div>
    </div>

    <offset-pagination
      v-if="legacyUi"
      :pagination="pagination"
      :disabled="loading"
      :show-prefix="false"
      @change="changePageOffset($event)"
    >
    </offset-pagination>
  </div>
</template>

<script lang="ts">
import {
  getExecutions,
  queryRunning,
} from "../../../library/services/executions";
import axios from "axios";
import { defineComponent, PropType } from "vue";
import moment, { MomentInput } from "moment";
import OffsetPagination from "../../../library/components/utils/OffsetPagination.vue";
import ActivityFilter from "./activityFilter.vue";
import ActivityListEaTable from "./ActivityListEaTable.vue";
import type {
  ActivityColumn,
  ActivityPageRequest,
} from "./ActivityListEaTableTypes";
import {
  executionState as normalizeExecutionState,
  KNOWN_EXECUTION_STATUSES,
} from "./executionState";
import { loadJsonData } from "../../utilities/loadJsonData";

import { EventBus, getRundeckContext } from "../../../library";
import { ExecutionBulkDeleteResponse } from "@rundeck/client/dist/lib/models";
import {
  Execution,
  ExecutionDate,
  Status,
} from "../../../library/types/executions/Execution";
import DOMPurify from "dompurify";
import * as DateTimeFormatters from "../../utilities/DateTimeFormatters";
import { api } from "../../../library/services/api";
import { getFeatureEnabled } from "../../../library/services/feature";

/**
 * Generate a URL
 * @param url
 * @param params
 * @returns {string}
 * @private
 */
function _genUrl(url: string, params: any) {
  let urlparams = [];
  if (typeof params == "string") {
    urlparams = [params];
  } else if (typeof params == "object") {
    for (const e in params) {
      urlparams.push(
        encodeURIComponent(e) + "=" + encodeURIComponent(params[e]),
      );
    }
  }
  return (
    url +
    (urlparams.length
      ? (url.indexOf("?") > 0 ? "&" : "?") + urlparams.join("&")
      : "")
  );
}

const knownStatusList = KNOWN_EXECUTION_STATUSES;

/** Activity columns shown by the next UI history table, in display order. */
const NEXT_UI_COLUMNS: ActivityColumn[] = [
  "status",
  "dateEnded",
  "nodes",
  "duration",
  "user",
  "title",
  "args",
  "id",
];

/** Maps activity table sort columns to persisted ExecutionQuery fields. */
const SERVER_SORT_FIELDS: Record<string, string> = {
  id: "id",
  dateEnded: "dateCompleted",
  user: "user",
};

/** Query keys that carry filter UI metadata or date-enable toggles rather than narrowing criteria. */
const NON_FILTER_QUERY_KEYS = new Set([
  "filterName",
  "dostartafterFilter",
  "dostartbeforeFilter",
  "doendafterFilter",
  "doendbeforeFilter",
]);

function nodeStats(execution: any) {
  const info = {
    total: 0,
    succeeded: 0,
    failed: 0,
  } as { [key: string]: number };

  // Parse new format with successfulNodes and failedNodes arrays
  if (execution.successfulNodes && Array.isArray(execution.successfulNodes)) {
    info.succeeded = execution.successfulNodes.length;
  }

  if (execution.failedNodes && Array.isArray(execution.failedNodes)) {
    info.failed = execution.failedNodes.length;
  }

  info.total = info.succeeded + info.failed;

  return info;
}

export default defineComponent({
  name: "ActivityList",
  components: {
    OffsetPagination,
    ActivityFilter,
    ActivityListEaTable,
  },
  props: {
    eventBus: {
      type: Object as PropType<typeof EventBus>,
      required: false,
    },
    displayMode: {
      type: String as PropType<string>,
      required: false,
    },
    /**
     * Set by the standalone Activity page. There, filters sync to the URL and
     * jobIdFilter is a user search filter; on pages that embed this list the
     * job is the hosting page's context.
     */
    isActivityPage: {
      type: Boolean,
      default: false,
    },
    /** Requests each execution's workflow summary (used by the Commands page). */
    includeExecutionSummary: {
      type: Boolean,
      default: false,
    },
    /** Columns of the next UI history table; pages drop ones they do not show. */
    nextUiColumns: {
      type: Array as PropType<ActivityColumn[]>,
      default: () => [...NEXT_UI_COLUMNS],
    },
  },

  data() {
    return {
      projectName: "",
      activityPageHref: "",
      sinceUpdatedUrl: "",
      reports: [] as Execution[],
      running: null as null | { executions: any[]; paging: any },
      lastDate: -1,
      pagination: {
        offset: 0,
        max: 10,
        total: -1,
      },
      filterOpts: {},
      showFilters: false,
      showBulkDelete: true,
      runningOpts: {
        loadRunning: true,
        allowAutoRefresh: true,
      } as { [key: string]: any },
      autorefresh: false,
      autorefreshms: 5000,
      autorefreshtimeout: null as null | any,
      sincecount: 0,
      loading: false,
      loadingRunning: false,
      loadError: null as null | string,
      momentJobFormat: "M/DD/YY h:mm a",
      momentRunFormat: "h:mm a",
      bulkEditMode: false,
      bulkSelectedIds: [] as string[],
      bulkEditProgress: false,
      bulkEditResults: null as null | ExecutionBulkDeleteResponse,
      bulkEditError: "",
      showBulkEditResults: false,
      showBulkEditConfirm: false,
      showBulkEditCleanSelections: false,
      highlightExecutionId: null,
      activityUrl: "",
      bulkDeleteUrl: "",
      auth: {
        projectAdmin: false,
        deleteExec: false,
      },
      query: {
        jobFilter: "",
        jobIdFilter: "",
        userFilter: "",
        execnodeFilter: "",
        titleFilter: "",
        statFilter: "",
        optionFilter: "",
        recentFilter: "",
        filterName: "",
      } as { [key: string]: string },
      currentFilter: "",
      disableRefresh: false,
      rundeckContext: getRundeckContext(),
      /** Whether the page is rendered in the next UI. */
      nextUiPage: loadJsonData("pageUiMeta")?.uiType === "next",
      /**
       * The `alphaUi` feature flag, which gates the new history table on next UI
       * pages. `null` until the flag has loaded, so neither table flashes first.
       */
      alphaUi: null as null | boolean,
      /** Error from the latest history query, cleared on each new query. */
      historyLoadError: null as null | string,
      /** Error from the latest running-executions query, cleared when running reloads succeed. */
      runningLoadError: null as null | string,
      /** Error from the latest since-updated query, cleared when since reloads succeed. */
      sinceLoadError: null as null | string,
      /** Identifies the latest history query; older responses are ignored. */
      activityRequestSequence: 0,
      /** Server sort requested by the next UI table, if any. */
      sort: null as null | { sortBy: string; sortOrder: string },
    };
  },
  computed: {
    /** Whether the new history table is shown: next UI pages with `alphaUi` on. */
    nextUi(): boolean {
      return this.nextUiPage && this.alphaUi === true;
    },
    /** Whether the legacy history table is shown: legacy pages, or `alphaUi` off. */
    legacyUi(): boolean {
      return !this.nextUiPage || this.alphaUi === false;
    },
    Status() {
      return Status;
    },
    /** Running, queued and scheduled executions pinned in the next UI table. */
    runningExecutions(): Execution[] {
      return (this.running && this.running.executions) || [];
    },
    /** Combined error surfaced by the next UI for history, running, or since-updated queries. */
    nextUiLoadError(): string | null {
      return (
        this.historyLoadError || this.runningLoadError || this.sinceLoadError
      );
    },
    /**
     * Whether the user narrowed the history with any filter. The page's own
     * job context (jobIdFilter) is not a user filter.
     */
    hasActiveFilters(): boolean {
      const context = this.pageContextKeys();
      return Object.entries(this.query).some(
        ([key, value]) =>
          !context.includes(key) &&
          !NON_FILTER_QUERY_KEYS.has(key) &&
          Boolean(value),
      );
    },
    /** Bulk selection exposed as numeric IDs for the next UI table. */
    eaSelectedIds(): number[] {
      return this.bulkSelectedIds.map(Number);
    },
    activityHref(): string {
      return _genUrl(this.activityPageHref, this.fullQueryParams());
    },
  },
  watch: {
    query: {
      handler() {
        this.reload();
        this.syncQueryToUrl();
      },
      deep: true,
    },
    autorefresh: {
      handler(newValue) {
        if (newValue) {
          //turn on
          this.startAutorefresh();
        } else {
          //turn off
          this.stopAutorefresh();
        }
      },
    },
  },
  mounted() {
    if (this.nextUiPage) {
      void getFeatureEnabled("alphaUi").then((enabled) => {
        this.alphaUi = enabled;
      });
    }
    if (this.rundeckContext.data.jobslistDateFormatMoment) {
      this.momentJobFormat = this.rundeckContext.data.jobslistDateFormatMoment;
    }

    this.projectName = this.rundeckContext.projectName;
    if (this.rundeckContext && this.rundeckContext.data) {
      this.auth.projectAdmin = this.rundeckContext.data["projectAdminAuth"];
      this.auth.deleteExec = this.rundeckContext.data["deleteExecAuth"];
      this.activityUrl = this.rundeckContext.data["activityUrl"];
      this.bulkDeleteUrl = this.rundeckContext.data["bulkDeleteUrl"];
      this.activityPageHref = this.rundeckContext.data["activityPageHref"];
      this.sinceUpdatedUrl = this.rundeckContext.data["sinceUpdatedUrl"];
      this.autorefreshms = this.rundeckContext.data["autorefreshms"] || 5000;

      if (
        this.rundeckContext.data["pagination"] &&
        this.rundeckContext.data["pagination"].max
      ) {
        this.pagination.max = this.rundeckContext.data["pagination"].max;
      }
      if (this.rundeckContext.data["filterOpts"]) {
        this.filterOpts = this.rundeckContext.data.filterOpts;
      }
      this.showFilters = true;
      if (this.rundeckContext.data["query"]) {
        this.query = Object.assign(
          {},
          this.query,
          this.rundeckContext.data["query"],
        );
      } else {
        this.loadActivity(0);
      }
      if (this.rundeckContext.data["runningOpts"]) {
        this.runningOpts = this.rundeckContext.data.runningOpts;
      }

      if (this.rundeckContext.data["viewOpts"]) {
        this.showBulkDelete = this.rundeckContext.data.viewOpts.showBulkDelete;
      }
      if (this.runningOpts["autorefresh"]) {
        this.autorefresh = true;
      } else if (this.runningOpts["loadRunning"]) {
        this.loadRunning();
      }
    }
  },
  methods: {
    momentFromNow(val: MomentInput) {
      return DateTimeFormatters.formatFromNow(val);
    },
    momentCalendarFormat(val: MomentInput) {
      return DateTimeFormatters.formatCalendar(val);
    },
    momentJobFormatDate(val: MomentInput) {
      return DateTimeFormatters.formatDate(val, this.momentJobFormat);
    },
    purify(text: string) {
      return DOMPurify.sanitize(text);
    },
    jobDurationPercentage(exec: Execution) {
      if (
        exec.job &&
        exec.job.averageDuration &&
        exec.dateStarted &&
        exec.dateStarted.date
      ) {
        const diff = moment().diff(moment(exec.dateStarted.date));
        return Math.min(
          Math.floor((diff / exec.job.averageDuration) * 100),
          100,
        );
      }
      return 0;
    },

    runningStartedDisplay(date: string) {
      if (!date) {
        return "";
      }
      return moment(date).fromNow();
    },
    executionScheduledDisplay(date: string) {
      if (!date) {
        return "";
      }
      return moment(date).toNow();
    },
    jobCompletedFormat(date: string) {
      if (!date) {
        return "";
      }
      return moment(date).format(this.momentJobFormat);
    },
    jobCompletedISOFormat(date: ExecutionDate) {
      if (!date) {
        return "";
      }
      return moment(date.date).toISOString();
    },
    jobCompletedFromNow(date: ExecutionDate) {
      if (!date) {
        return "";
      }
      return moment(date.date).fromNow();
    },
    isRecentCalendarDate(date: string) {
      if (!date) {
        return false;
      }
      return moment().diff(moment(date), "days") <= 7;
    },
    runningStatusTooltip(exec: Execution) {
      if (exec.status?.toString() === "queued") {
        return this.$t("job.execution.queued");
      } else if (
        exec.status == "scheduled" &&
        exec.dateStarted &&
        exec.dateStarted.date
      ) {
        return this.$t("job.execution.starting.0", [
          this.runningStartedDisplay(exec.dateStarted.date),
        ]);
      } else if (exec.dateStarted && exec.dateStarted.date) {
        const startmo = moment(exec.dateStarted.date);
        if (exec.job && exec.job.averageDuration) {
          const expected = startmo.clone();
          expected.add(exec.job.averageDuration, "ms");
          return this.$t("info.started.expected.0.1", [
            startmo.fromNow(),
            expected.fromNow(),
          ]);
        }
        return this.$t("info.started.0", [startmo.fromNow()]);
      }
      return "";
    },
    toggleSelectId(id: string) {
      const ndx = this.bulkSelectedIds.indexOf(id);
      if (ndx >= 0) {
        //remove
        this.bulkSelectedIds.splice(ndx, 1);
      } else {
        this.bulkSelectedIds.push(id);
      }
    },
    selectId(id: string) {
      const ndx = this.bulkSelectedIds.indexOf(id);
      if (ndx < 0) {
        this.bulkSelectedIds.push(id);
      }
    },
    deselectId(id: string) {
      const ndx = this.bulkSelectedIds.indexOf(id);
      if (ndx >= 0) {
        //remove
        this.bulkSelectedIds.splice(ndx, 1);
      }
    },
    middleClickRow(rpt: Execution) {
      window.open(rpt.permalink, "_blank");
    },
    autoBulkEdit(rpt: Execution) {
      if (!this.bulkEditMode) {
        window.location = rpt.permalink;
      } else if (
        rpt.id &&
        rpt.status !== "running" &&
        rpt.status !== "scheduled" &&
        rpt.status !== "queued"
      ) {
        this.toggleSelectId(rpt.id);
      }
    },
    bulkEditSelectAll() {
      this.reports.forEach((val: Execution) => this.selectId(val.id));
    },
    bulkEditDeselectAll() {
      this.reports.forEach((val: Execution) => this.deselectId(val.id));
    },
    bulkEditDeselectAllPages() {
      this.bulkSelectedIds = [];
    },
    isCustomStatus(status: string) {
      return knownStatusList.indexOf(status) < 0;
    },
    isCustomReportStatus(rpt: any) {
      return this.isCustomStatus(this.reportState(rpt));
    },
    executionStateCss(status: string) {
      return this.executionState(status).toUpperCase();
    },
    reportStateCss(rpt: any) {
      return this.executionStateCss(this.reportState(rpt));
    },
    formatDurationMomentHumanize(execution: any) {
      // Calculate duration from dateStarted and dateEnded
      let ms = 0;

      if (execution.dateStarted && execution.dateEnded) {
        // New format: unixtime in milliseconds
        const startTime = execution.dateStarted.unixtime;
        const endTime = execution.dateEnded.unixtime;
        ms = endTime - startTime;
      }

      moment.relativeTimeThreshold("ss", -1);
      if (ms < 0) {
        return "";
      }
      const duration = moment.duration(ms);
      return duration.humanize();
    },
    calculateLastDate(
      query: { [key: string]: string },
      offset: number,
    ): number {
      // Calculate lastDate based on query filters (replicating backend logic)
      const curdate = new Date();
      let calculatedLastDate = curdate.getTime();

      // Apply filter-based logic for lastDate calculation
      if (query.recentFilter || query.doendafterFilter) {
        if (query.doendbeforeFilter && query.endbeforeFilter) {
          const endbeforeTime = new Date(query.endbeforeFilter).getTime();
          // Use current time only if it's before the endbeforeFilter
          if (curdate.getTime() >= endbeforeTime) {
            calculatedLastDate = -1;
          }
        }
        // Otherwise, calculatedLastDate remains as current time
      }

      // If offset > 0, reset lastDate
      if (offset && offset > 0) {
        calculatedLastDate = -1;
      }

      return calculatedLastDate;
    },
    executionState(status: string) {
      return normalizeExecutionState(status);
    },
    /**
     * Applies a page, page size or sort change from the next UI table.
     * @param request requested offset, page size and sort column
     */
    onEaPage(request: ActivityPageRequest) {
      const sortBy = request.sortField
        ? SERVER_SORT_FIELDS[request.sortField]
        : undefined;
      this.sort = sortBy
        ? {
            sortBy,
            sortOrder: request.sortOrder === 1 ? "ascending" : "descending",
          }
        : null;
      this.pagination.max = request.max;
      this.loadActivity(request.offset);
    },
    /** Clears every user filter, keeping the page's job context. */
    clearFilters() {
      const context = this.pageContextKeys();
      this.query = Object.fromEntries(
        Object.keys(this.query).map((key) => [
          key,
          context.includes(key) ? this.query[key] : "",
        ]),
      );
    },
    /**
     * Query keys set by the hosting page rather than by the user: `adhoc` on the
     * Commands page, and the job of a page that embeds this list (on the
     * Activity page itself, a job ID is the user's search, see isActivityPage).
     */
    pageContextKeys(): string[] {
      return this.isActivityPage ? ["adhoc"] : ["adhoc", "jobIdFilter"];
    },
    /**
     * Stores the bulk selection made in the next UI table.
     * @param ids selected execution IDs
     */
    onEaSelection(ids: number[]) {
      // Row clicks and the legacy checkboxes store the execution's numeric id,
      // so keep the same runtime values despite the legacy string typing.
      this.bulkSelectedIds = [...ids] as unknown as string[];
    },
    reportState(rpt: Execution) {
      return this.executionState(rpt.status);
    },
    reload() {
      this.reports = [] as Execution[];
      this.pagination.total = -1;
      this.lastDate = -1;
      this.sincecount = 0;
      this.loadActivity(0);
    },
    async bulkDeleteExecutions(ids: string[]) {
      this.bulkEditProgress = true;
      this.showBulkEditResults = true;
      try {
        const response = await api.post("executions/delete", { ids });
        //check response is not in 200 range and throw error...
        if (response.status < 200 || response.status >= 300) {
          this.bulkEditProgress = false;

          this.bulkEditError =
            response.data?.message ||
            `Failed to delete executions: ${response.status} ${response.statusText}`;
          return;
        }
        this.bulkEditResults = response.data;

        this.bulkEditProgress = false;
        this.bulkSelectedIds = [];
        if (this.bulkEditResults.allsuccessful) {
          this.bulkEditMode = false;
        }
        this.loadActivity(this.pagination.offset);
      } catch (error) {
        this.bulkEditProgress = false;
        this.bulkEditError = (error as Error).message || (error as string);
      }
    },
    performBulkDelete() {
      this.showBulkEditConfirm = false;
      this.bulkDeleteExecutions(this.bulkSelectedIds);
    },
    async loadSince() {
      if (this.lastDate < 0) {
        return;
      }
      this.sinceLoadError = null;
      try {
        const response = await axios.get(this.sinceUpdatedUrl, {
          headers: { "x-rundeck-ajax": true },
          params: Object.assign(
            { offset: this.pagination.offset, max: this.pagination.max },
            this.query,
            { since: this.lastDate },
          ),
          withCredentials: true,
        });

        if (
          this.lastDate > 0 &&
          response.data.since &&
          response.data.since.count
        ) {
          this.sincecount = response.data.since.count;
        }
      } catch (error) {
        this.disableRefresh = !this.disableRefresh;
        this.loadError = (error as Error).message;
        this.sinceLoadError = this.loadError;
      }
    },
    async loadRunning() {
      this.loadingRunning = true;
      this.runningLoadError = null;
      const qparams: { [key: string]: string } = {};

      // include scheduled and queued on running list.
      qparams.includePostponed = "true";

      if (this.query.jobIdFilter) {
        qparams.jobIdFilter = this.query.jobIdFilter;
      }

      try {
        const response = await queryRunning(this.projectName, qparams);
        this.running = {
          executions: response.results,
          paging: response.paging,
        };
        this.loadingRunning = false;
        this.eventBus.emit(
          "activity-nowrunning-count",
          this.running.executions.length,
        );
      } catch (error) {
        this.disableRefresh = !this.disableRefresh;
        this.loadingRunning = false;
        this.loadError = (error as Error).message;
        this.runningLoadError = this.loadError;
      }
    },
    async loadActivity(offset: number) {
      const requestId = ++this.activityRequestSequence;
      this.historyLoadError = null;
      this.loading = true;
      this.pagination.offset = offset;
      const xquery = this.parseToExecutionQuery();

      try {
        const response = await getExecutions(
          this.projectName,
          Object.assign({ offset: offset, max: this.pagination.max }, xquery),
        );
        if (requestId !== this.activityRequestSequence) {
          return;
        }
        this.loading = false;
        if (response) {
          this.pagination.offset = response.paging.offset;
          this.pagination.total = response.paging.total;

          this.lastDate = this.calculateLastDate(xquery, offset);
          this.reports = response.results.map((rpt: Execution) => {
            rpt.node = nodeStats(rpt);
            return rpt;
          });
          this.eventBus &&
            this.eventBus.emit("activity-query-result", response);
        }
      } catch (error) {
        if (requestId !== this.activityRequestSequence) {
          return;
        }
        this.loading = false;
        this.loadError = (error as Error).message;
        this.historyLoadError = this.loadError;
      }
    },
    parseToExecutionQuery() {
      const xquery: { [key: string]: string } = {};

      if (this.query.jobIdFilter) {
        xquery["includeJobRef"] = "true";
        xquery["jobIdListFilter"] = this.query.jobIdFilter;
      }
      //map query to ExecutionQuery
      if (this.query.statFilter !== undefined && this.query.statFilter !== "") {
        xquery["statusFilter"] = this.executionState(this.query.statFilter);
      }
      if (this.query.titleFilter) {
        xquery["adhocStringFilter"] = this.query.titleFilter;
      }
      if (this.query.execnodeFilter) {
        xquery["nodeFilter"] = this.query.execnodeFilter;
      }

      //exclude running executions from history list
      xquery["excludeRunning"] = "true";
      if (this.includeExecutionSummary) {
        // Job / Command text for jobless executions, as the old table showed;
        // the API skips it by default and the cost is bounded by the page size.
        xquery["executionSummary"] = "true";
      }

      Object.assign(xquery, this.query);
      if (this.sort) {
        Object.assign(xquery, this.sort);
      }
      return xquery;
    },
    changePageOffset(offset: number) {
      if (this.loading) {
        return;
      }
      this.loadActivity(offset);
    },
    checkrefresh(time: number = 0) {
      if (!this.loadingRunning && this.autorefresh && !this.disableRefresh) {
        const delay: number = time ? new Date().getTime() - time : 0;
        let ms = this.loadError ? this.autorefreshms * 10 : this.autorefreshms;
        ms = time > 0 ? Math.min(60000, Math.max(ms, 5 * delay)) : 0;
        this.autorefreshtimeout = setTimeout(() => {
          const cur = new Date();
          Promise.all([this.loadRunning(), this.loadSince()]).then(() =>
            this.checkrefresh(cur.getTime()),
          );
        }, ms);
      }
    },
    startAutorefresh() {
      this.checkrefresh();
    },
    stopAutorefresh() {
      if (this.autorefreshtimeout) {
        clearTimeout(this.autorefreshtimeout);
        this.autorefreshtimeout = null;
      }
    },
    fullQueryParams(): any {
      const params = {} as { [key: string]: string };
      for (const v in this.query) {
        if (this.query[v]) {
          params[v] = this.query[v];
        }
      }
      return params;
    },
    syncQueryToUrl() {
      // Reflect the current filters in the address bar (without navigating) so
      // that browser back/forward restores the filter state instead of losing
      // it. See https://github.com/rundeck/rundeck/issues/10031 -- filters
      // previously only lived in component state, so opening an execution and
      // going back returned to the URL as it was on the original page load.
      if (
        typeof history.replaceState !== "function" ||
        !this.activityPageHref
      ) {
        return;
      }
      // This component is also embedded on other pages that share the same
      // bootstrap data shape (e.g. the ad hoc Command page sets
      // activityPageHref to the standalone Activity page's URL even though
      // the browser is on /command/run). Only the Activity page itself
      // (isActivityPage) owns the address bar.
      if (!this.isActivityPage) {
        return;
      }
      // Merge into the existing query string rather than reusing activityHref
      // wholesale (which only reflects this.query): the URL may already carry
      // params this component doesn't manage, e.g. ?max=1 for page size, and
      // replacing the whole query string would silently drop them.
      const params = new URLSearchParams(window.location.search);
      Object.keys(this.query).forEach((key) => params.delete(key));
      Object.entries(this.fullQueryParams()).forEach(([key, value]) => {
        params.set(key, value);
      });
      const queryString = params.toString();
      const activityPath = this.activityPageHref.split("?")[0];
      const url = activityPath + (queryString ? `?${queryString}` : "");
      history.replaceState(history.state, "", url);
    },
  },
});
</script>
<!-- eslint-disable-next-line vue/enforce-style-attribute -- styles child component markup -->
<style lang="scss">
.activity-list .table {
  margin-bottom: 0;
}

.activity-list__eventargs {
  max-width: 250px;
}

.activity-list__eventargs-string {
  display: inline-block;
  overflow-x: auto;
  max-width: 100%;
  white-space: nowrap;
}

.activity-list__new-results {
  display: block;
  width: 100%;
  margin-bottom: var(--sizes-2);
  padding: var(--sizes-2);
  border: var(--sizes-px) solid var(--colors-blue-500);
  border-radius: var(--sizes-1);
  background: var(--colors-white);
  color: var(--colors-blue-500);
  cursor: pointer;
  text-align: center;
}

.loading-area {
  padding: 50px;
  background: var(--background-color-accent-lvl2);
  font-size: 14px;
  text-align: center;

  .loading-text {
    font-style: italic;
    color: var(--font-color);
  }
}

td.eventtitle.adhoc {
  font-style: italic;
}

.table.activity-list-table {
  > tbody > tr {
    > td.eventicon {
      width: 24px;
      padding: 0 0 0 10px;
    }

    > td.node-stats {
      white-space: nowrap;
      text-align: right;
      width: 5%;
    }
  }
}

$since-bg: #ccf;
.table tbody.since-count-data {
  background: $since-bg;
  color: white;

  > tr > td {
    padding: 2px;
  }

  > tr:hover {
    background: var(--background-color-accent-lvl2);
  }
}

.running-executions + .history-executions,
.running-executions + .since-count-data,
.since-count-data + .history-executions {
  > tr:first-child > td {
    border-top: 2px solid $since-bg;
  }
}

.progress {
  height: 20px;
  margin: 0;
}

.missed {
  background-color: var(--warning-bg-color);
  --text-muted-color: var(--font-color);
  --text-secondary-color: var(--font-color);
}

.spacing-x {
  * + * {
    margin-left: var(--spacing-1);
  }
}

.spacing-x-2 {
  * + * {
    margin-left: var(--spacing-2);
  }
}
</style>
