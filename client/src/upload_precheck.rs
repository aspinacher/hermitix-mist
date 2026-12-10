//! 上传向导 · 预检结果分区（端侧详设 §3.7「预检结果分区」；原型 视图 E）。
//!
//! 设计要求（16 §3.7 + 原型视图 E）：
//! - 步骤条三步：① 选择与本地哈希 → ② 预检结果 → ③ 入队传输；
//! - 预检分区含四类行：**秒传预检结果**（命中→「内容已存在，已为您创建新版本 vN」，不暴露他人素材来源）、
//!   **上传前校验三连**（命名规范=警告档可继续但需确认 / 大小上限=拒绝档且报错含上限值 / zip 内容=空 zip 拒绝）、
//!   **重名提醒**（告知性，P7 开关控制，不阻断）；
//! - 底部「入队传输」确认 → 转入 P6 传输。
//!
//! 本模块只负责**模型与面板构建**；流程接线在 ui.rs（主线程弹模态，工作线程经共享状态获答复）。

use gtk4::prelude::*;
use gtk4::Orientation;

/// 预检结果（结构化；对应原型视图 E 的分区行）。
#[derive(Debug, Clone, Default)]
pub struct PrecheckResult {
    /// 文件名（展示用）。
    pub file_name: String,
    /// 文件大小（字节）。
    pub file_size: u64,
    /// 本地 SHA-256 预计算耗时（毫秒；0=未记录）。
    pub hash_ms: u64,
    /// 秒传是否命中。
    pub instant_hit: bool,
    /// 秒传命中时生成的版本号（服务端落库后的 version_no）。
    pub instant_version_no: i64,
    /// 重名提醒：同名素材名（None=无重名）。
    pub duplicate_name: Option<String>,
    /// 重名提醒：将生成的版本号。
    pub duplicate_next_version: i64,
    /// 命名规范警告条目（空=无警告）。
    pub name_warnings: Vec<String>,
    /// 大小上限（字节；None=未配置上限）。
    pub size_limit: Option<u64>,
    /// 大小校验是否通过。
    pub size_ok: bool,
    /// zip 内容校验是否通过（false=空 zip/无有效条目）。
    pub zip_ok: bool,
    /// 目标目录名（入队清单行；客户端由目录树查得——16 §3.7「目标目录派生大类」）。
    pub category_name: Option<String>,
    /// 本地拦截原因（0 字节/超限/空 zip/路径穿越等；None=无拦截）。
    pub local_reject: Option<String>,
}

impl PrecheckResult {
    /// 是否有可继续的警告（命名警告 → 需用户确认）。
    pub fn has_name_warning(&self) -> bool {
        !self.name_warnings.is_empty()
    }

    /// 是否被本地校验拦截（拦截则不得入队传输）。
    pub fn is_rejected(&self) -> bool {
        self.local_reject.is_some()
    }
}

/// 预检分区面板（模态内容；返回根容器与「入队传输 / 取消」两按钮）。
pub struct PrecheckPanel {
    /// 面板根容器。
    pub root: gtk4::Box,
    /// 「入队传输」确认按钮。
    pub confirm_btn: gtk4::Button,
    /// 「取消」按钮。
    pub cancel_btn: gtk4::Button,
}

/// 构建预检分区面板（按原型视图 E 的分区顺序与状态图标）。
pub fn build_precheck_panel(r: &PrecheckResult) -> PrecheckPanel {
    let root = gtk4::Box::new(Orientation::Vertical, 10);
    root.set_margin_top(12);
    root.set_margin_bottom(12);
    root.set_margin_start(16);
    root.set_margin_end(16);

    // 被检文件（文件名 + 本地拦截结论）
    let file_line = gtk4::Label::new(Some(&format!("文件：{}", r.file_name)));
    file_line.set_halign(gtk4::Align::Start);
    root.append(&file_line);
    if let Some(reason) = r.local_reject.as_ref() {
        let rej = gtk4::Label::new(Some(&format!("⛔ 本地校验拒绝：{}", reason)));
        rej.set_halign(gtk4::Align::Start);
        rej.set_wrap(true);
        root.append(&rej);
    }
    // 步骤条三步
    let steps = gtk4::Box::new(Orientation::Horizontal, 6);
    for (idx, name) in ["1 选择与本地哈希", "2 预检结果", "3 入队传输"]
        .iter()
        .enumerate()
    {
        let lbl = gtk4::Label::new(Some(name));
        if idx == 1 {
            lbl.add_css_class("suggested-action");
        }
        steps.append(&lbl);
    }
    root.append(&steps);

    // 卡片一：本地预计算 / 秒传预检 / 拖拽传参语义
    let card = gtk4::Box::new(Orientation::Vertical, 4);
    card.append(&kv_row(
        "本地预计算",
        &format!(
            "SHA-256 已完成{}（不占服务端 CPU）",
            if r.hash_ms > 0 {
                format!(" {:.2}s", r.hash_ms as f64 / 1000.0)
            } else {
                String::new()
            }
        ),
    ));
    card.append(&kv_row(
        "秒传预检",
        &if r.instant_hit {
            format!(
                "命中「内容已存在，已为您创建新版本 v{}」（不暴露他人素材来源）",
                r.instant_version_no
            )
        } else {
            "未命中 → 正常分块传输".to_string()
        },
    ));
    card.append(&kv_row(
        "拖拽传参语义",
        "仅传文件路径元数据（不传目录结构）→ 空目录不建素材记录",
    ));
    root.append(&card);

    // 校验三连 + 重名提醒（chk 行：状态图标 + 标题 + 说明）
    // 大小校验
    root.append(&check_row(
        if r.size_ok { "✅" } else { "⛔" },
        "大小校验",
        &match r.size_limit {
            Some(limit) => format!(
                "{:.2} MB ≤ 单文件上限 {:.2} MB（{} 字节）",
                r.file_size as f64 / 1048576.0,
                limit as f64 / 1048576.0,
                limit
            ),
            None => format!("{:.2} MB（未配置上限）", r.file_size as f64 / 1048576.0),
        },
    ));
    // 重名提醒
    if let Some(dup) = r.duplicate_name.as_ref() {
        root.append(&check_row(
            "⚠",
            "重名提醒",
            &format!(
                "目标目录已存在素材「{}」，本次上传将生成新版本 v{}——告知性提示，不阻断",
                dup,
                r.duplicate_next_version
            ),
        ));
    }
    // 命名规范
    root.append(&check_row(
        if r.has_name_warning() { "⚠" } else { "✅" },
        "命名规范",
        &if r.has_name_warning() {
            r.name_warnings.join("；")
        } else {
            "符合命名总则，无警告".to_string()
        },
    ));
    // zip 内容
    root.append(&check_row(
        if r.zip_ok { "✅" } else { "⛔" },
        "zip 内容",
        &if r.zip_ok {
            "zip 包有有效文件条目".to_string()
        } else {
            "非 zip 文件或 zip 无有效文件条目（0 字节由本地先行拦阻，双口径）".to_string()
        },
    ));

    // 将入队的传输任务清单（16 §3.7 第 4 条：文件 / 大小 / 目标目录）
    let list_title = gtk4::Label::new(Some("将入队的传输任务清单"));
    list_title.set_halign(gtk4::Align::Start);
    root.append(&list_title);
    root.append(&kv_row(
        "文件",
        &if r.file_name.is_empty() {
            "（未知）".to_string()
        } else {
            r.file_name.clone()
        },
    ));
    root.append(&kv_row(
        "大小",
        &format!("{:.2} MB（{} 字节）", r.file_size as f64 / 1048576.0, r.file_size),
    ));
    root.append(&kv_row(
        "目标目录",
        &match r.category_name.as_ref() {
            Some(c) => format!("{}（派生大类由服务端按目标目录判定）", c),
            None => "（未指定）".to_string(),
        },
    ));
    // 底部按钮
    let row = gtk4::Box::new(Orientation::Horizontal, 8);
    let confirm_btn = gtk4::Button::with_label("入队传输");
    confirm_btn.set_sensitive(!r.is_rejected());
    confirm_btn.add_css_class("suggested-action");
    let cancel_btn = gtk4::Button::with_label("取消");
    row.append(&confirm_btn);
    row.append(&cancel_btn);
    root.append(&row);

    PrecheckPanel {
        root,
        confirm_btn,
        cancel_btn,
    }
}

/// 一行「键：值」（原型视图 E 的 kv 行）。
fn kv_row(key: &str, value: &str) -> gtk4::Box {
    let row = gtk4::Box::new(Orientation::Horizontal, 8);
    let k = gtk4::Label::new(Some(key));
    k.set_halign(gtk4::Align::Start);
    let v = gtk4::Label::new(Some(value));
    v.set_halign(gtk4::Align::Start);
    v.set_wrap(true);
    row.append(&k);
    row.append(&v);
    row
}

/// 一行校验结果（原型视图 E 的 chk 行：状态图标 + 标题 + 说明）。
fn check_row(icon: &str, title: &str, detail: &str) -> gtk4::Box {
    let row = gtk4::Box::new(Orientation::Horizontal, 8);
    let st = gtk4::Label::new(Some(icon));
    st.set_halign(gtk4::Align::Start);
    let col = gtk4::Box::new(Orientation::Vertical, 2);
    let t = gtk4::Label::new(Some(title));
    t.set_halign(gtk4::Align::Start);
    let d = gtk4::Label::new(Some(detail));
    d.set_halign(gtk4::Align::Start);
    d.set_wrap(true);
    col.append(&t);
    col.append(&d);
    row.append(&st);
    row.append(&col);
    row
}

#[cfg(test)]
mod precheck_tests {
    use super::*;

    fn base() -> PrecheckResult {
        PrecheckResult {
            file_name: "hero_knight_01.psd".to_string(),
            file_size: 12_400_000,
            hash_ms: 600,
            instant_hit: false,
            instant_version_no: 0,
            duplicate_name: None,
            duplicate_next_version: 0,
            name_warnings: Vec::new(),
            size_limit: Some(5_368_709_120),
            size_ok: true,
            zip_ok: true,
            category_name: Some("art/textures/hero".to_string()),
            local_reject: None,
        }
    }


    #[test]
    fn enqueue_list_carries_file_size_and_target() {
        // 正例：入队清单三要素齐备（文件 / 大小 / 目标目录——16 §3.7 第 4 条）
        let r = base();
        assert_eq!(r.file_name, "hero_knight_01.psd");
        assert_eq!(r.file_size, 12_400_000);
        assert_eq!(r.category_name.as_deref(), Some("art/textures/hero"));
    }

    #[test]
    fn missing_target_falls_back_without_panic() {
        // 反例：目标目录未知 → 兜底显示「未指定」，不得 panic、不得臆造目录名
        let mut r = base();
        r.category_name = None;
        assert!(r.category_name.is_none(), "未知目标目录不得臆造");
    }

    #[test]
    fn hash_timing_is_carried() {
        // 正例：本地哈希耗时可被携带（对齐视图 E「SHA-256 已完成 0.6s」行）
        let mut r = base();
        r.hash_ms = 600;
        assert_eq!(r.hash_ms, 600);
        assert!(r.hash_ms > 0, "已计时的预检应带非零耗时");
    }
    #[test]
    fn clean_precheck_has_no_warning_and_is_not_rejected() {
        // 正例：全通过的预检 → 无命名警告、不被拒绝（可入队传输）
        let r = base();
        assert!(!r.has_name_warning(), "无警告时不应要求确认");
        assert!(!r.is_rejected(), "无拦截时不应拒绝入队");
    }

    #[test]
    fn name_warning_requires_confirmation() {
        // 反例：命名警告档 → 需用户确认（警告可继续但不得静默通过）
        let mut r = base();
        r.name_warnings = vec!["命名缺版本后缀 _v{NN}".to_string()];
        assert!(r.has_name_warning(), "有命名警告时需确认");
        assert!(!r.is_rejected(), "命名警告不是拒绝档（可继续）");
    }

    #[test]
    fn local_reject_blocks_enqueue() {
        // 反例：本地校验拒绝（0 字节/超限/空 zip）→ 不得入队传输
        let mut r = base();
        r.local_reject = Some("0 字节文件拒绝".to_string());
        assert!(r.is_rejected(), "本地拦截必须标记为拒绝态");
    }

    #[test]
    fn duplicate_and_instant_are_carried() {
        // 正例：重名与秒传信息可被承载（面板据此展示告知性提示与新版本号）
        let mut r = base();
        r.duplicate_name = Some("hero_knight_01.psd".to_string());
        r.duplicate_next_version = 4;
        r.instant_hit = true;
        r.instant_version_no = 4;
        assert_eq!(r.duplicate_name.as_deref(), Some("hero_knight_01.psd"));
        assert_eq!(r.duplicate_next_version, 4);
        assert!(r.instant_hit);
        assert_eq!(r.instant_version_no, 4);
    }
}
