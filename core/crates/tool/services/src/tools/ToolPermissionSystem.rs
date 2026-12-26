use std::collections::{BTreeMap, BTreeSet};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard, Weak};

use serde::{Deserialize, Serialize};

use operit_store::PreferencesDataStore::{
    stringPreferencesKey, PreferencesDataStore, PreferencesDataStoreError,
};

use operit_tools::ToolExecutionManager::{AITool, ToolEffect};

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum AiPermissionMode {
    Disabled,
    ReadOnly,
    WorkspaceWrite,
    Full,
}

impl AiPermissionMode {
    pub fn fromString(value: Option<&str>) -> Result<Self, PreferencesDataStoreError> {
        match value {
            None => Ok(Self::WorkspaceWrite),
            Some("Disabled") | Some("DISABLED") => Ok(Self::Disabled),
            Some("ReadOnly") | Some("READ_ONLY") => Ok(Self::ReadOnly),
            Some("WorkspaceWrite") | Some("WORKSPACE_WRITE") => Ok(Self::WorkspaceWrite),
            Some("Full") | Some("FULL") => Ok(Self::Full),
            Some(value) => Err(PreferencesDataStoreError::Message(format!(
                "unknown AI permission mode: {value}"
            ))),
        }
    }

    pub fn name(&self) -> &'static str {
        match self {
            Self::Disabled => "Disabled",
            Self::ReadOnly => "ReadOnly",
            Self::WorkspaceWrite => "WorkspaceWrite",
            Self::Full => "Full",
        }
    }

    pub fn allowsEffect(&self, effect: ToolEffect) -> bool {
        match (self, effect) {
            (Self::Disabled, _) => false,
            (Self::ReadOnly, ToolEffect::READ) => true,
            (Self::ReadOnly, ToolEffect::WRITE) => false,
            (Self::WorkspaceWrite | Self::Full, _) => true,
        }
    }
}

/// Result returned by an interactive permission requester.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PermissionRequestResult {
    /// Allow only the current tool request.
    ALLOW,
    /// Deny the current tool request.
    DENY,
    /// Allow matching tool requests until this runtime session ends.
    ALLOW_SESSION,
    /// Report a failed approval request without claiming that the user denied it.
    ERROR(String),
}

type AsyncPermissionRequestFuture =
    Pin<Box<dyn Future<Output = PermissionRequestResult> + Send + 'static>>;
type AsyncPermissionRequester = Arc<
    dyn Fn(AITool, String, Option<String>) -> AsyncPermissionRequestFuture + Send + Sync + 'static,
>;
type OperationDescriptionGenerator = Arc<dyn Fn(&AITool) -> String + Send + Sync + 'static>;

/// Locks, recovering the guard if a previous holder panicked instead of cascading the failure.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Drops cache entries whose storage owner or permission system has been released.
fn pruneDead<T: ?Sized, U>(entries: &mut Vec<(Weak<T>, Weak<U>)>) {
    entries.retain(|(owner, system)| owner.strong_count() > 0 && system.upgrade().is_some());
}

struct ToolPermissionSystemInner {
    dataStore: PreferencesDataStore,
    operationDescriptionRegistry: Mutex<BTreeMap<String, OperationDescriptionGenerator>>,
    asyncPermissionRequester: Mutex<Option<AsyncPermissionRequester>>,
    /// Session approvals scoped by chat: (chatId, tool name). A grant in one
    /// chat never authorizes the same tool in another chat or with no chat.
    sessionApprovedTools: Mutex<BTreeSet<(Option<String>, String)>>,
}

/// Persists tool permission policy and mediates interactive permission checks.
#[derive(Clone)]
pub struct ToolPermissionSystem {
    inner: Arc<ToolPermissionSystemInner>,
}

impl ToolPermissionSystem {
    /// Shares policy and session approvals only within the explicitly supplied storage owner.
    pub fn withStorage(storage: Arc<dyn operit_host_api::RuntimeStorageHost>) -> Self {
        type Systems = Vec<(
            Weak<dyn operit_host_api::RuntimeStorageHost>,
            Weak<ToolPermissionSystemInner>,
        )>;
        static SYSTEMS: std::sync::OnceLock<Mutex<Systems>> = std::sync::OnceLock::new();
        let owner = Arc::downgrade(&storage);
        let mut systems = lock(SYSTEMS.get_or_init(Default::default));
        // The cache holds only weak references: a strong clone here would keep
        // dataStore's storage host alive forever, so its Weak could never die.
        pruneDead(&mut systems);
        if let Some(inner) = systems
            .iter()
            .find(|(key, _)| Weak::ptr_eq(key, &owner))
            .and_then(|(_, system)| system.upgrade())
        {
            return Self { inner };
        }
        let system = Self {
            inner: Arc::new(ToolPermissionSystemInner {
                dataStore: PreferencesDataStore::newWithStorage(
                    storage, operit_util::RuntimeStorageLayout::TOOL_PERMISSIONS_PREFERENCES_PATH,
                ),
                operationDescriptionRegistry: Mutex::new(BTreeMap::new()),
                asyncPermissionRequester: Mutex::new(None),
                sessionApprovedTools: Mutex::new(BTreeSet::new()),
            }),
        };
        systems.push((owner, Arc::downgrade(&system.inner)));
        system
    }

    /// Returns the preferences key used for the global tool permission setting.
    #[allow(non_snake_case)]
    fn AI_PERMISSION_MODE() -> operit_store::PreferencesDataStore::PreferencesKey {
        stringPreferencesKey("ai_permission_mode")
    }

    /// Registers a human-readable operation description generator for a tool.
    #[allow(non_snake_case)]
    pub fn registerOperationDescription<F>(&self, toolName: &str, descriptionGenerator: F)
    where
        F: Fn(&AITool) -> String + Send + Sync + 'static,
    {
        lock(&self.inner.operationDescriptionRegistry)
            .insert(toolName.to_string(), Arc::new(descriptionGenerator));
    }

    /// Installs the asynchronous callback used when a tool requires user approval.
    #[allow(non_snake_case)]
    pub fn setAsyncPermissionRequester<F, TFuture>(&self, requester: F)
    where
        F: Fn(AITool, String, Option<String>) -> TFuture + Send + Sync + 'static,
        TFuture: Future<Output = PermissionRequestResult> + Send + 'static,
    {
        *lock(&self.inner.asyncPermissionRequester) =
            Some(Arc::new(move |tool, description, chatId| {
                Box::pin(requester(tool, description, chatId))
            }));
    }

    /// Removes the active interactive permission requester.
    #[allow(non_snake_case)]
    pub fn clearAsyncPermissionRequester(&self) {
        *lock(&self.inner.asyncPermissionRequester) = None;
    }

    /// Clears approvals that were granted for the current runtime session.
    #[allow(non_snake_case)]
    pub fn clearSessionApprovals(&self) {
        lock(&self.inner.sessionApprovedTools).clear();
    }

    /// Saves the global AI permission mode used to allow or block tool effects.
    #[allow(non_snake_case)]
    pub fn saveAiPermissionMode(
        &self,
        mode: AiPermissionMode,
    ) -> Result<(), PreferencesDataStoreError> {
        self.inner.dataStore.edit(|preferences| {
            preferences.set(&Self::AI_PERMISSION_MODE(), mode.name().to_string());
        })
    }

    /// Reads the global AI permission mode used to allow or block tool effects.
    #[allow(non_snake_case)]
    pub fn getAiPermissionMode(&self) -> Result<AiPermissionMode, PreferencesDataStoreError> {
        let preferences = self.inner.dataStore.data()?;
        AiPermissionMode::fromString(preferences.getTyped::<String>(&Self::AI_PERMISSION_MODE())?.as_deref())
    }

    /// Builds the description shown to the requester for a tool invocation.
    #[allow(non_snake_case)]
    pub fn getOperationDescription(&self, tool: &AITool) -> String {
        lock(&self.inner.operationDescriptionRegistry)
            .get(&tool.name)
            .map(|generator| generator(tool))
            .unwrap_or_else(|| format!("Tool operation: {}", tool.name))
    }

    /// Asynchronously requests approval for a tool invocation that can escape the sandbox boundary.
    #[allow(non_snake_case)]
    pub async fn checkSandboxEscapeApprovalAsync(
        &self,
        tool: &AITool,
        chatId: Option<String>,
    ) -> Result<bool, PreferencesDataStoreError> {
        self.requestPermissionAsync(tool, chatId).await
    }

    /// Reports whether an interactive permission requester is currently
    /// installed, so front-end observers can refresh their prompt state.
    #[allow(non_snake_case)]
    pub fn refreshPermissionRequestState(&self) -> bool {
        lock(&self.inner.asyncPermissionRequester).is_some()
    }

    fn isSessionApproved(&self, chatId: &Option<String>, toolName: &str) -> bool {
        lock(&self.inner.sessionApprovedTools).contains(&(chatId.clone(), toolName.to_string()))
    }

    fn approveForSession(&self, chatId: Option<String>, toolName: &str) {
        lock(&self.inner.sessionApprovedTools).insert((chatId, toolName.to_string()));
    }

    /// Awaits one registered approval callback and applies its result to session state.
    #[allow(non_snake_case)]
    async fn requestPermissionAsync(
        &self,
        tool: &AITool,
        chatId: Option<String>,
    ) -> Result<bool, PreferencesDataStoreError> {
        if self.isSessionApproved(&chatId, &tool.name) {
            return Ok(true);
        }

        let description = self.getOperationDescription(tool);
        let requester = lock(&self.inner.asyncPermissionRequester).clone();
        let result = match requester {
            Some(callback) => callback(tool.clone(), description, chatId.clone()).await,
            None => PermissionRequestResult::ERROR("Tool approval requester is not installed.".into()),
        };

        self.applyPermissionResult(tool, chatId, result)
    }

    /// Applies an approval decision to the current tool request and session state.
    #[allow(non_snake_case)]
    fn applyPermissionResult(
        &self,
        tool: &AITool,
        chatId: Option<String>,
        result: PermissionRequestResult,
    ) -> Result<bool, PreferencesDataStoreError> {
        match result {
            PermissionRequestResult::ALLOW => Ok(true),
            PermissionRequestResult::DENY => Ok(false),
            PermissionRequestResult::ERROR(error) => Err(PreferencesDataStoreError::Message(
                format!("Tool approval failed: {error}"),
            )),
            PermissionRequestResult::ALLOW_SESSION => {
                self.approveForSession(chatId, &tool.name);
                Ok(true)
            }
        }
    }
}

#[cfg(test)]
mod owner_tests {
    use super::*;

    /// Reuses the owning runtime's callbacks and session grants without sharing another identity's state.
    #[test]
    fn permission_handles_share_only_with_their_storage_owner() {
        let root = std::env::temp_dir().join(format!("operit-permission-owners-{}", uuid::Uuid::new_v4()));
        let first: Arc<dyn operit_host_api::RuntimeStorageHost> = Arc::new(
            operit_host_native_storage::NativeRuntimeStorageHost::new(root.join("first"), root.join("first-workspaces")),
        );
        let second: Arc<dyn operit_host_api::RuntimeStorageHost> = Arc::new(
            operit_host_native_storage::NativeRuntimeStorageHost::new(root.join("second"), root.join("second-workspaces")),
        );
        let firstSystem = ToolPermissionSystem::withStorage(first.clone());
        let firstAgain = ToolPermissionSystem::withStorage(first);
        let secondSystem = ToolPermissionSystem::withStorage(second);
        assert!(Arc::ptr_eq(&firstSystem.inner, &firstAgain.inner));
        firstSystem.approveForSession(Some("chat-a".into()), "write_file");
        assert!(firstAgain.isSessionApproved(&Some("chat-a".into()), "write_file"));
        assert!(!secondSystem.isSessionApproved(&Some("chat-a".into()), "write_file"));
    }
}

#[cfg(test)]
mod permission_mode_tests {
    use super::AiPermissionMode;
    use operit_tools::ToolExecutionManager::ToolEffect;

    #[test]
    fn disabled_mode_has_a_stable_value_and_rejects_every_effect() {
        assert_eq!(AiPermissionMode::fromString(Some("Disabled")).unwrap(), AiPermissionMode::Disabled);
        assert_eq!(AiPermissionMode::Disabled.name(), "Disabled");
        assert_eq!(serde_json::to_string(&AiPermissionMode::Disabled).unwrap(), "\"Disabled\"");
        assert!(!AiPermissionMode::Disabled.allowsEffect(ToolEffect::READ));
        assert!(!AiPermissionMode::Disabled.allowsEffect(ToolEffect::WRITE));
    }
}

#[cfg(test)]
mod hardening_tests {
    use super::*;

    #[test]
    fn prune_dead_drops_released_owners_and_systems() {
        let liveOwner = Arc::new(());
        let liveSystem = Arc::new(());
        let mut entries = vec![
            (Arc::downgrade(&liveOwner), Arc::downgrade(&liveSystem)),
            (Weak::new(), Arc::downgrade(&liveSystem)),
            (Arc::downgrade(&liveOwner), Weak::new()),
        ];
        pruneDead(&mut entries);
        assert_eq!(entries.len(), 1);
    }

    #[test]
    fn lock_recovers_from_poisoning() {
        let mutex = Arc::new(Mutex::new(41));
        let holder = mutex.clone();
        let _ = std::panic::catch_unwind(move || {
            let mut guard = holder.lock().unwrap();
            *guard += 1;
            panic!("poison the mutex");
        });
        assert_eq!(*lock(&mutex), 42);
    }

    #[test]
    fn session_approval_is_scoped_to_its_chat() {
        let root = std::env::temp_dir().join(format!("operit-permission-scope-{}", uuid::Uuid::new_v4()));
        let storage: Arc<dyn operit_host_api::RuntimeStorageHost> = Arc::new(
            operit_host_native_storage::NativeRuntimeStorageHost::new(root.join("a"), root.join("a-workspaces")),
        );
        let system = ToolPermissionSystem::withStorage(storage);
        system.approveForSession(Some("chat-a".into()), "write_file");
        assert!(system.isSessionApproved(&Some("chat-a".into()), "write_file"));
        assert!(!system.isSessionApproved(&Some("chat-b".into()), "write_file"));
        assert!(!system.isSessionApproved(&None, "write_file"));
        assert!(!system.isSessionApproved(&Some("chat-a".into()), "delete_file"));
    }
}
