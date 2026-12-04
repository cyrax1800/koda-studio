use zed_extension_api::{
    self as zed,
    lsp::{Completion, CompletionKind, Symbol, SymbolKind},
    serde_json,
    settings::LspSettings,
    CodeLabel, CodeLabelSpan, LanguageServerId, Result, Worktree,
};

const SERVER_ID: &str = "koda";

struct KodaExtension;

impl KodaExtension {
    fn home_dir(env: &[(String, String)]) -> Option<String> {
        env.iter()
            .find(|(k, v)| k == "HOME" && !v.is_empty())
            .map(|(_, v)| v.clone())
            .or_else(|| std::env::var("HOME").ok().filter(|v| !v.is_empty()))
    }

    fn launcher(worktree: &Worktree, env: &[(String, String)]) -> String {
        if let Some(path) = worktree.which("koda-lsp") {
            return path;
        }
        match Self::home_dir(env) {
            Some(home) => format!("{home}/.koda-studio/bin/koda-lsp"),
            None => "koda-lsp".to_string(),
        }
    }

    fn index_dir(worktree: &Worktree, env: &[(String, String)]) -> String {
        let hash = fnv1a_hex(&worktree.root_path());
        match Self::home_dir(env) {
            Some(home) => format!("{home}/.cache/koda-studio/zed-index/{hash}"),
            None => format!("/tmp/koda-studio/zed-index/{hash}"),
        }
    }
}

fn fnv1a_hex(input: &str) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in input.as_bytes() {
        hash ^= u64::from(*b);
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("{hash:016x}")
}

impl zed::Extension for KodaExtension {
    fn new() -> Self {
        KodaExtension
    }

    fn language_server_command(&mut self, _id: &LanguageServerId, worktree: &Worktree) -> Result<zed::Command> {
        let mut env = worktree.shell_env();
        let binary = LspSettings::for_worktree(SERVER_ID, worktree).ok().and_then(|s| s.binary);
        if let Some(extra) = binary.as_ref().and_then(|b| b.env.clone()) {
            env.extend(extra);
        }
        let command = binary
            .as_ref()
            .and_then(|b| b.path.clone())
            .unwrap_or_else(|| Self::launcher(worktree, &env));
        let mut args = binary.and_then(|b| b.arguments).unwrap_or_default();
        args.extend(["--root".to_string(), worktree.root_path()]);
        Ok(zed::Command { command, args, env })
    }

    fn language_server_initialization_options(
        &mut self,
        _id: &LanguageServerId,
        worktree: &Worktree,
    ) -> Result<Option<serde_json::Value>> {
        let env = worktree.shell_env();
        let data = format!("{}/.gradle/koda", worktree.root_path());
        let mut options = serde_json::json!({
            "modulesFile": format!("{data}/modules.json"),
            "indexDir": Self::index_dir(worktree, &env),
            "watchFiles": true,
        });
        let user = LspSettings::for_worktree(SERVER_ID, worktree)
            .ok()
            .and_then(|s| s.initialization_options);
        if let (Some(serde_json::Value::Object(user)), Some(target)) = (user, options.as_object_mut()) {
            target.extend(user);
        }
        Ok(Some(options))
    }

    fn label_for_completion(&self, _id: &LanguageServerId, completion: Completion) -> Option<CodeLabel> {
        let name = completion.label.as_str();
        let detail_suffix = completion
            .label_details
            .as_ref()
            .and_then(|d| d.detail.as_deref())
            .unwrap_or("");
        let description = completion
            .label_details
            .as_ref()
            .and_then(|d| d.description.as_deref())
            .filter(|d| !d.is_empty());

        let (code, mut spans, filter_range) = match completion.kind? {
            CompletionKind::Function | CompletionKind::Method | CompletionKind::Constructor => {
                let sig = if detail_suffix.is_empty() {
                    format!("fun {name}()")
                } else {
                    format!("fun {name}{detail_suffix}")
                };
                let shown_end = 4 + name.len() + detail_suffix.len();
                let mut spans = vec![CodeLabelSpan::code_range(4..shown_end)];
                if let Some(ret) = completion.detail.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    let clean = ret.trim_start_matches(':').trim();
                    if !clean.is_empty() && !detail_suffix.contains(clean) {
                        spans.push(CodeLabelSpan::literal(format!(": {clean}"), Some("type".to_string())));
                    }
                }
                (sig, spans, (0..name.len()).into())
            }
            CompletionKind::Class
            | CompletionKind::Interface
            | CompletionKind::Struct
            | CompletionKind::Enum
            | CompletionKind::TypeParameter => {
                let code = format!("class {name}");
                let spans = vec![CodeLabelSpan::code_range(6..code.len())];
                (code, spans, (0..name.len()).into())
            }
            CompletionKind::Property
            | CompletionKind::Field
            | CompletionKind::Variable
            | CompletionKind::Constant
            | CompletionKind::EnumMember => {
                let code = match completion.detail.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    Some(ty) => format!("val {name}: {}", ty.trim_start_matches(':').trim()),
                    None => format!("val {name}"),
                };
                let spans = vec![CodeLabelSpan::code_range(4..code.len())];
                (code, spans, (0..name.len()).into())
            }
            CompletionKind::Keyword => {
                let spans = vec![CodeLabelSpan::literal(name.to_string(), Some("keyword".to_string()))];
                (name.to_string(), spans, (0..name.len()).into())
            }
            _ => return None,
        };

        if let Some(desc) = description {
            spans.push(CodeLabelSpan::literal(format!("  {desc}"), Some("comment".to_string())));
        }

        Some(CodeLabel {
            code,
            spans,
            filter_range,
        })
    }

    fn label_for_symbol(&self, _id: &LanguageServerId, symbol: Symbol) -> Option<CodeLabel> {
        let name = symbol.name.as_str();
        let (code, display_range, filter_range) = match symbol.kind {
            SymbolKind::Class | SymbolKind::Struct => {
                let code = format!("class {name}");
                let len = code.len();
                (code, 0..len, 6..len)
            }
            SymbolKind::Interface => {
                let code = format!("interface {name}");
                let len = code.len();
                (code, 0..len, 10..len)
            }
            SymbolKind::Enum => {
                let code = format!("enum class {name}");
                let len = code.len();
                (code, 0..len, 11..len)
            }
            SymbolKind::Object => {
                let code = format!("object {name}");
                let len = code.len();
                (code, 0..len, 7..len)
            }
            SymbolKind::Function | SymbolKind::Method => {
                let code = format!("fun {name}()");
                let end = 4 + name.len();
                (code, 0..end, 4..end)
            }
            SymbolKind::Constructor => {
                let code = format!("constructor {name}");
                let len = code.len();
                (code, 0..len, 12..len)
            }
            SymbolKind::Property | SymbolKind::Field | SymbolKind::Variable => {
                let code = format!("val {name}");
                let len = code.len();
                (code, 0..len, 4..len)
            }
            SymbolKind::Constant => {
                let code = format!("const val {name}");
                let len = code.len();
                (code, 0..len, 10..len)
            }
            SymbolKind::Package | SymbolKind::Namespace | SymbolKind::Module => {
                let code = format!("package {name}");
                let len = code.len();
                (code, 0..len, 8..len)
            }
            SymbolKind::EnumMember => {
                let code = format!("enum class E {{ {name} }}");
                let start = 15;
                let end = start + name.len();
                (code, start..end, 0..name.len())
            }
            _ => return None,
        };

        Some(CodeLabel {
            code,
            spans: vec![CodeLabelSpan::code_range(display_range)],
            filter_range: filter_range.into(),
        })
    }
}

zed::register_extension!(KodaExtension);
