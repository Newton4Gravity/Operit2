/** User-facing strings per locale. Chinese is authoritative; unknown locales fall back to English. */
const zh = {
  suspendedNotice: "启用编程套装期间，角色卡、角色记忆及依赖角色卡的插件会暂停。停用后按原有设置恢复。",
  codingPrompt: "编程提示词",
  agentsMdNotice: "工作区的 AGENTS.md 会自动加入。",
  projectMemory: "项目记忆",
  projectMemorySubtitle: "在后台追加对话总结",
  projectMemoryDescription: "总结追加到项目或对话产出目录的 .operit/coding-memory.md。AI 按需搜索，记忆不会自动载入。",
  queueStatus: "队列 {0} 项 · 失败 {1} 项",
  retrying: "正在重试…",
  retryFailedSummaries: "重试失败总结",
  saving: "正在保存…",
  saveSettings: "保存设置",
  unsavedChanges: "有未保存的修改",
  loadingSettings: "正在加载设置…",
  reload: "重新加载",
  settingsSaved: "设置已保存。",
  summariesRequeued: "已将失败的总结重新加入队列。",
  memorySummaryFailed: "编程记忆总结失败：{0}。可在编程套装设置中重试。",
};

type Messages = { [K in keyof typeof zh]: string };

const en: Messages = {
  suspendedNotice: "While the Coding Suite is enabled, character cards, character memory, and plugins that depend on character cards are paused. They resume with their previous settings when you turn it off.",
  codingPrompt: "Coding Prompt",
  agentsMdNotice: "The workspace AGENTS.md is included automatically.",
  projectMemory: "Project Memory",
  projectMemorySubtitle: "Append conversation summaries in the background",
  projectMemoryDescription: "Summaries are appended to .operit/coding-memory.md in the project or conversation output folder. The AI searches it when needed; memory is not loaded automatically.",
  queueStatus: "Queued {0} · Failed {1}",
  retrying: "Retrying…",
  retryFailedSummaries: "Retry failed summaries",
  saving: "Saving…",
  saveSettings: "Save Settings",
  unsavedChanges: "Unsaved changes",
  loadingSettings: "Loading settings…",
  reload: "Reload",
  settingsSaved: "Settings saved.",
  summariesRequeued: "Failed summaries were added back to the queue.",
  memorySummaryFailed: "Coding memory summary failed: {0}. You can retry it in Coding Suite settings.",
};

const ru: Messages = {
  suspendedNotice: "Пока инструменты разработки включены, карточки персонажей, память персонажей и зависящие от них плагины приостановлены. После отключения они возобновят работу с прежними настройками.",
  codingPrompt: "Инструкции для кода",
  agentsMdNotice: "Файл AGENTS.md рабочей области добавляется автоматически.",
  projectMemory: "Память проекта",
  projectMemorySubtitle: "Добавлять итоги разговоров в фоне",
  projectMemoryDescription: "Итоги добавляются в .operit/coding-memory.md в папке проекта или результата разговора. ИИ ищет в нём при необходимости; память не загружается автоматически.",
  queueStatus: "В очереди {0} · Ошибок {1}",
  retrying: "Повтор…",
  retryFailedSummaries: "Повторить неудачные итоги",
  saving: "Сохранение…",
  saveSettings: "Сохранить настройки",
  unsavedChanges: "Есть несохранённые изменения",
  loadingSettings: "Загрузка настроек…",
  reload: "Перезагрузить",
  settingsSaved: "Настройки сохранены.",
  summariesRequeued: "Неудачные итоги снова добавлены в очередь.",
  memorySummaryFailed: "Не удалось создать итог памяти проекта: {0}. Повторить можно в настройках инструментов разработки.",
};

const messages: Record<string, Messages> = { zh, en, ru };

/** Resolves a host locale tag to its dictionary, falling back to English. */
export function lang(locale: string): Messages {
  const code = (locale || "").trim().toLowerCase().replace(/_/g, "-");
  return messages[code] ?? messages[code.split("-")[0]] ?? en;
}

/** All message keys; adding a key here forces every locale above to provide it. */
export type Label = keyof Messages;

/** Selects user-facing text for the current host locale. */
export function text(label: Label): string {
  return lang(getLang())[label];
}

/** Fills positional {0}, {1}… placeholders without treating values as replacement patterns. */
export function format(label: Label, ...values: (string | number)[]): string {
  return values.reduce<string>((m, v, i) => m.replace(`{${i}}`, () => String(v)), text(label));
}
