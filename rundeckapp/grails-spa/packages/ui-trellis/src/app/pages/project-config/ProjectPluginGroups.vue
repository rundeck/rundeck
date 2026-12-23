<template>
  <div class>
    <div v-if="title" class>
      <h3 class>
        {{ title }}
        <a
          v-if="mode !== 'edit'"
          class="btn btn-primary btn-sm"
          @click="mode = 'edit'"
        >
          <i class="glyphicon glyphicon-pencil"></i>
          {{ $t("Edit") }}
        </a>
      </h3>
    </div>

    <div class>
      <div v-if="errors.length > 0" class="alert alert-danger">
        <ul>
          <li v-for="(error, index) in errors" :key="'error_' + index">
            {{ error }}
          </li>
        </ul>
      </div>
      <div>
        <a
          v-if="mode !== 'edit'"
          class="btn btn-primary btn-sm"
          @click="mode = 'edit'"
        >
          <i class="glyphicon glyphicon-pencil"></i>
          {{ $t("Edit") }}
        </a>
        <div v-if="help" class="help-block">{{ help }}</div>

        <div class="list-group">
          <div
            v-for="(plugin, index) in workingData"
            :key="'pluginStorageAccessplugin_' + index"
            class="list-group-item"
          >
            <plugin-config
              :key="plugin.entry.type + 'title/' + index"
              :mode="'title'"
              :service-name="serviceName"
              :provider="plugin.entry.type"
              :show-description="true"
              @has-key-storage-access="hasKeyStorageAccess"
            >
            </plugin-config>
            <plugin-config
              :key="plugin.entry.type + '_config/' + index"
              v-model="plugin.entry"
              :mode="
                editFocus === index
                  ? plugin.create
                    ? 'create'
                    : 'edit'
                  : 'show'
              "
              :service-name="serviceName"
              :provider="plugin.entry.type"
              :config="plugin.entry.config"
              :show-title="false"
              :show-description="false"
              :validation="plugin.validation"
              :validation-warning-text="$t('Validation errors')"
              @input="configUpdated"
            >
              <template v-if="mode === 'edit'" #extra>
                <div class="row">
                  <div class="col-xs-12 col-sm-12">
                    <span v-if="editFocus === -1">
                      <a
                        :key="'edit'"
                        class="btn btn-default btn-xs"
                        @click="editPlugin(index, plugin)"
                        >{{ $t("Edit") }}</a
                      >
                    </span>
                    <span v-if="editFocus === index">
                      <a
                        :key="'save'"
                        class="btn btn-cta btn-xs"
                        @click="savePlugin(plugin)"
                        >{{ $t("Save") }}</a
                      >
                      <a
                        class="btn btn-default btn-xs"
                        @click="didCancel(plugin)"
                        >{{ $t("Cancel") }}</a
                      >
                    </span>
                    <span v-if="plugin.modified" class="small text-info">
                      <i class="fas fa-pen-square"></i>
                      Modified
                    </span>
                    <div
                      v-if="editFocus === -1 || editFocus === index"
                      class="btn-group pull-right"
                    >
                      <btn
                        class="btn-xs btn-danger"
                        :disabled="editFocus !== -1 && editFocus !== index"
                        @click="removePlugin(plugin)"
                      >
                        {{ $t("Delete") }}
                        <i class="fas fa-minus"></i>
                      </btn>
                    </div>
                  </div>
                </div>
              </template>
            </plugin-config>
            <slot
              name="item-extra"
              :plugin="plugin"
              :edit-focus="editFocus === index"
              :mode="mode"
            ></slot>
          </div>
          <div
            v-if="workingData.length < 1 && showEmpty"
            class="list-group-item"
          >
            <slot name="empty-message">
              <span class="text-muted">
                {{ $t("No Plugin Groups Configured", { serviceName }) }}
              </span>
            </slot>
          </div>
        </div>
        <div v-if="mode === 'edit' && editFocus === -1" class="card-footer">
          <btn
            type="primary"
            data-testid="project-plugin-groups-add-button"
            @click="modalAddOpen = true"
          >
            <i class="fas fa-plus"></i>
            {{ $t("Plugin Config") }}
          </btn>

          <modal
            id="add-new-modal"
            data-testid="project-plugin-groups-add-modal"
            ref="modal"
            v-model="modalAddOpen"
            :title="$t('Plugin Config')"
            size="lg"
            append-to-body
          >
            <div class="list-group">
              <a
                v-for="plugin in filteredPluginProviders"
                :key="plugin.name"
                href="#"
                :aria-label="plugin.title"
                class="list-group-item"
                @click="addPlugin(plugin.name)"
              >
                <plugin-info
                  :detail="plugin"
                  :show-description="true"
                  :show-extended="false"
                  description-css="help-block"
                >
                  <i class="glyphicon glyphicon-plus text-muted"></i>
                </plugin-info>
              </a>
            </div>
            <template #footer>
              <div>
                <btn @click="modalAddOpen = false">{{ $t("Cancel") }}</btn>
              </div>
            </template>
          </modal>
        </div>
        <div v-if="mode === 'edit' && editFocus === -1" class="card-footer">
          <slot name="footer"></slot>
        </div>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
import { defineComponent } from "vue";
import { Notification } from "uiv";
import { getRundeckContext, RundeckContext } from "../../../library";
import PluginInfo from "../../../library/components/plugins/PluginInfo.vue";
import PluginConfig from "../../../library/components/plugins/pluginConfig.vue";
import pluginService from "../../../library/modules/pluginService";
import PluginValidation from "../../../library/interfaces/PluginValidation";
import type { PluginConfig as PluginConfigData } from "../../../library/interfaces/PluginConfig";
import type { PluginProviderDescription } from "../../../library/modules/pluginService";

type PluginConf = PluginConfigData;

interface PluginGroupsData {
  config: PluginConf[];
}

interface EditedProjectPluginConfigEntry {
  entry: PluginConf;
}
interface ProjectPluginConfigEntry {
  entry: PluginConf;
  extra?: PluginConf;
  validation?: PluginValidation;
  create?: boolean;
  origIndex?: number;
  modified?: boolean;
  configSet?: boolean;
}

const array_clone = <T extends object>(arr: T[]): T[] =>
  arr.map((val) => Object.assign({}, val));
export default defineComponent({
  name: "App",
  components: {
    PluginInfo,
    PluginConfig,
  },
  props: {
    editMode: {
      type: Boolean,
      default: false,
    },
    modeToggle: {
      type: Boolean,
      default: true,
    },
    showEmpty: {
      type: Boolean,
      default: true,
    },
    serviceName: String,
    title: {
      required: false,
      type: String,
    },
    configPrefix: String,
    additionalProps: { required: false, type: Object },
    help: { required: false, type: String },
    editButtonText: { required: false, type: String },
  },
  emits: ["input", "saved", "plugin-storage-access"],
  data() {
    return {
      loaded: false,
      modified: false,
      mode: this.editMode ? "edit" : "show",
      project: "",
      rdBase: "",
      cancelUrl: "",
      contextConfig: [] as PluginConf[],
      pluginConfigs: [] as ProjectPluginConfigEntry[],
      workingData: [] as ProjectPluginConfigEntry[],
      editedPlugins: {} as { [key: string]: EditedProjectPluginConfigEntry },
      pluginData: {} as { [key: string]: PluginConf },
      configOrig: [] as PluginConf[],
      rundeckContext: {} as RundeckContext,
      modalAddOpen: false,
      pluginProviders: [] as PluginProviderDescription[],
      pluginLabels: {} as Record<string, string>,
      projectSettings: {} as Record<string, unknown>,
      editFocus: -1,
      errors: [] as string[],
      pluginStorageAccess: [] as string[],
    };
  },
  watch: {
    // A plugin's fields are only committed (and written to the hidden form
    // field the page submits) once its own Save is clicked. Hide the
    // page-level Save button for as long as an entry is open for editing,
    // the same way the resource model source page hides its main Save
    // while a plugin config form is open, so it can't be clicked mid-edit
    // and silently discard the in-progress values.
    editFocus(newFocus: number) {
      getRundeckContext().eventBus.emit(
        "project-plugin-group-editing",
        newFocus !== -1,
      );
    },
  },
  computed: {
    exportedData(): PluginConfigData[] {
      const data: PluginConfigData[] = [];
      const inputData = this.pluginConfigs;
      inputData.forEach((plugin) => {
        data.push({ type: plugin.entry.type, config: plugin.entry.config });
      });
      return data;
    },
    filteredPluginProviders(): PluginProviderDescription[] {
      return this.pluginProviders.filter((plugin) => !plugin.configSet);
    },
  },
  async mounted() {
    this.project = window._rundeck.projectName;
    const pluginGroups = window._rundeck.data.pluginGroups as PluginGroupsData;
    this.contextConfig = pluginGroups.config;
    await this.getPluginConfigs();
  },
  beforeUnmount() {
    // Don't leave the page-level Save button hidden if this widget goes
    // away mid-edit.
    getRundeckContext().eventBus.emit("project-plugin-group-editing", false);
  },
  methods: {
    notifyError(msg: string) {
      Notification.notify({
        type: "danger",
        title: "An Error Occurred",
        content: msg,
        duration: 0,
      });
    },

    notifySuccess(title: string, msg: string) {
      Notification.notify({
        type: "success",
        title: title,
        content: msg,
        duration: 5000,
      });
    },
    createConfigEntry(entry: PluginConf): ProjectPluginConfigEntry {
      return {
        entry: { type: entry.type, config: Object.assign({}, entry.config) },
      } as ProjectPluginConfigEntry;
    },

    serializeConfigEntry(
      entry: ProjectPluginConfigEntry,
    ): PluginConfigData & { serviceName: string } {
      return {
        type: entry.entry.type,
        serviceName: "PluginGroup",
        config: Object.assign({}, entry.entry.config),
      };
    },
    addPlugin(provider: string) {
      this.modalAddOpen = false;
      this.workingData.push({
        entry: { type: provider, config: {} },
        extra: { config: {} },
        create: true,
      } as ProjectPluginConfigEntry);

      this.setFocus(this.workingData.length - 1);
    },
    setFocus(focus: number) {
      this.editFocus = focus;
    },
    editPlugin(index: number, plugin: ProjectPluginConfigEntry) {
      this.editFocus = index;
      this.editedPlugins[plugin.entry.type] = { entry: plugin.entry };
    },
    didCancel(plugin: ProjectPluginConfigEntry) {
      if (this.errors.length > 0 && !this.editedPlugins[plugin.entry.type]) {
        this.errors = [];
        this.removePlugin(plugin);
      } else {
        this.editFocus = -1;
        this.errors = [];
        const found = this.workingData.indexOf(plugin);
        if (this.editedPlugins[plugin.entry.type]) {
          this.workingData[found].entry =
            this.editedPlugins[plugin.entry.type].entry;
          this.pluginConfigs = array_clone(this.workingData);
        } else {
          this.removePlugin(plugin);
        }
      }
    },
    async savePlugin(plugin: ProjectPluginConfigEntry) {
      if (this.errors.length > 0) {
        this.errors = [];
      }

      const type = plugin.entry.type;
      this.pluginProviders.forEach((item: PluginProviderDescription) => {
        if (item.name == type) {
          item.configSet = true;
        }
      });
      //validate
      const validation: PluginValidation =
        await pluginService.validatePluginConfig(
          this.serviceName,
          plugin.entry.type,
          plugin.entry.config,
        );
      if (!validation.valid) {
        plugin.validation = validation;
        return;
      }
      delete plugin.validation;
      this.pluginConfigs = array_clone(this.workingData);
      plugin.create = false;
      plugin.modified = true;
      this.setFocus(-1);
      this.$emit("input", this.exportedData);
    },
    removePlugin(plugin: ProjectPluginConfigEntry) {
      const type = plugin.entry.type;
      this.pluginProviders.forEach((item: PluginProviderDescription) => {
        if (item.name == type) {
          item.configSet = false;
        }
      });
      const found = this.workingData.indexOf(plugin);
      this.workingData.splice(found, 1);
      this.pluginConfigs = array_clone(this.workingData);
      this.$emit("input", this.exportedData);
      this.cleanStorageAccess(plugin);
      this.setFocus(-1);
    },

    movePlugin(index: number, plugin: ProjectPluginConfigEntry, shift: number) {
      const found = this.workingData.indexOf(plugin);
      const item = this.workingData.splice(found, 1)[0];
      const newindex = found + shift;
      this.workingData.splice(newindex, 0, item);
      this.pluginConfigs = array_clone(this.workingData);
      this.editFocus = -1;
    },
    didSave() {
      if (this.modeToggle) {
        this.mode = "show";
      }
    },
    async savePlugins() {
      this.$emit("saved", this.pluginConfigs);
    },
    configUpdated() {
      this.modified = true;
    },
    hasKeyStorageAccess(provider: string) {
      this.pluginStorageAccess.push(provider);
      this.$emit("plugin-storage-access", [provider]);
    },
    cleanStorageAccess(plugin: ProjectPluginConfigEntry) {
      const pluginStorageAccess: string[] = [];
      this.pluginStorageAccess.forEach((pluginAccess: string) => {
        if (pluginAccess !== plugin.entry.type) {
          pluginStorageAccess.push(pluginAccess);
        }
      });

      this.pluginStorageAccess = pluginStorageAccess;
    },
    async getPluginConfigs() {
      const projectPluginConfigList = [] as ProjectPluginConfigEntry[];
      const data = await pluginService.getPluginProvidersForService(
        this.serviceName,
      );

      if (data?.service) {
        this.pluginProviders = data.descriptions;
        this.pluginLabels = data.labels;

        this.contextConfig.forEach((provider2: PluginConf) => {
          const projectPluginConfig = {
            entry: provider2,
            create: true,
          } as ProjectPluginConfigEntry;
          projectPluginConfigList.push(projectPluginConfig);
          this.pluginProviders.forEach(
            (provider: PluginProviderDescription) => {
              if (provider.name === provider2.type) {
                provider["configSet"] = true;
              }
            },
          );
        });
        this.loaded = true;
      }

      this.workingData = projectPluginConfigList;
      this.pluginConfigs = array_clone(projectPluginConfigList);
      this.$emit("input", this.exportedData);
    },
  },
});
</script>
