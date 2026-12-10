//! TASK-044：上传重名语义的数据模型测试（独立测试文件——避免改动 api.rs 的测试模块结构）。
//!
//! 正例：预检返回重名信息 → 可解析出素材名与下一版本号（客户端据此提示「将生成新版本 vN」）；
//! 反例：无重名时字段缺省为 None（不臆造重名提示）。

#[cfg(test)]
mod upload_models_test {
    use crate::api::{UploadCompleteData, UploadInitData, UploadTaskData};

    #[test]
    fn upload_init_parses_instant_shape_without_task_id() {
        // 正例：秒传命中响应无 task_id（服务端已在预检内落库）→ 必须能解析
        let json = r#"{"asset_id":36,"version_id":40,"blob_id":25,"version_no":2,
                    "is_new_version":true,"instant":true,"warnings":["命名缺版本后缀 _v{NN}"]}"#;
        let data: UploadInitData = serde_json::from_str(json).expect("秒传响应应能解析");
        assert_eq!(data.instant, Some(true));
        assert_eq!(data.asset_id, Some(36));
        assert_eq!(data.version_id, Some(40));
        assert_eq!(data.version_no, Some(2));
        assert_eq!(data.is_new_version, Some(true));
        assert!(data.task_id.is_none(), "秒传响应无任务句柄");
        assert_eq!(data.warnings.as_ref().map(|w| w.len()), Some(1));
    }

    #[test]
    fn upload_init_parses_regular_task_shape() {
        // 反例：常规任务响应可解析且 task_id 存在（与秒传形态严格区分）
        let json = r#"{"task_id":33,"sha256":"a","size":25,"total_chunks":1,"status":"UPLOADING",
                    "warnings":["命名缺版本后缀 _v{NN}"]}"#;
        let data: UploadInitData = serde_json::from_str(json).expect("常规响应应能解析");
        assert_eq!(data.task_id, Some(33));
        assert_eq!(data.status.as_deref(), Some("UPLOADING"));
        assert_eq!(data.instant, None, "常规响应不带 instant 标志");
        assert_eq!(data.total_chunks, Some(1));
    }

    #[test]
    fn upload_task_data_parses_duplicate_info() {
        let json = r#"{"task_id":1,"sha256":"a","size":3,"total_chunks":1,"status":"UPLOADING",
                    "duplicate":{"asset_id":7,"asset_name":"同名甲","next_version_no":2}}"#;
        let data: UploadTaskData = serde_json::from_str(json).expect("应能解析");
        let dup = data.duplicate.expect("应含重名信息");
        assert_eq!(dup.asset_id, 7);
        assert_eq!(dup.asset_name, "同名甲");
        assert_eq!(dup.next_version_no, 2);
    }

    #[test]
    fn upload_task_data_without_duplicate_is_ok() {
        let json = r#"{"task_id":1,"sha256":"a","size":3,"total_chunks":1,"status":"UPLOADING"}"#;
        let data: UploadTaskData = serde_json::from_str(json).expect("应能解析");
        assert!(data.duplicate.is_none(), "无重名时不应有提示数据");
    }

    #[test]
    fn upload_complete_data_parses_new_version_marker() {
        let json = r#"{"asset_id":7,"version_id":9,"blob_id":2,"sha256":"a",
                    "version_no":2,"is_new_version":true}"#;
        let data: UploadCompleteData = serde_json::from_str(json).expect("应能解析");
        assert_eq!(data.version_no, Some(2));
        assert_eq!(data.is_new_version, Some(true));
    }
}
