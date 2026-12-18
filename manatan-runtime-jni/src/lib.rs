use std::sync::Arc;

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jbyteArray, jlong, jstring};
use jni::{JNIEnv, JavaVM};
use serde::{Deserialize, Serialize};
use wasmtime::component::{Component, Linker};
use wasmtime::{Config, Engine, Store, StoreLimits, StoreLimitsBuilder};

wasmtime::component::bindgen!({
    world: "extension",
    path: "wit/world.wit",
});

use exports::manatan::extensions::guest::BinaryOutput;
use manatan::extensions::{assets, cookies, host, net, services, store, webview};

struct HostState {
    jvm: Arc<JavaVM>,
    callback: GlobalRef,
    limits: StoreLimits,
}

impl HostState {
    fn with_env<R>(&self, f: impl FnOnce(&mut JNIEnv, &JObject) -> anyhow::Result<R>) -> Result<R, String> {
        let mut env = self
            .jvm
            .attach_current_thread()
            .map_err(|e| format!("JNI attach failed: {e}"))?;
        let obj = self.callback.as_obj();
        let res = f(&mut env, obj);
        if let Err(err) = res {
            if let Ok(true) = env.exception_check() {
                if let Ok(exc) = env.exception_occurred() {
                    let _ = env.exception_clear();
                    if let Ok(msg_val) = env.call_method(&exc, "toString", "()Ljava/lang/String;", &[]) {
                        if let Ok(msg_obj) = msg_val.l() {
                            if let Ok(jstr) = env.get_string(&JString::from(msg_obj)) {
                                return Err(String::from(jstr));
                            }
                        }
                    }
                }
                let _ = env.exception_clear();
            }
            return Err(err.to_string());
        }
        Ok(res.unwrap())
    }
}

fn check_jni_exception(env: &mut JNIEnv) -> anyhow::Result<()> {
    if env.exception_check()? {
        let exc = env.exception_occurred()?;
        env.exception_clear()?;
        let msg_obj = env.call_method(&exc, "toString", "()Ljava/lang/String;", &[])?.l()?;
        let msg: String = env.get_string(&JString::from(msg_obj))?.into();
        anyhow::bail!("{msg}");
    }
    Ok(())
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct NetRequestJson {
    method: String,
    url: String,
    cookie_url: Option<String>,
    headers: Vec<(String, String)>,
    body: Option<Vec<u8>>,
    timeout_ms: Option<u32>,
    redirect_policy: Option<String>,
    max_body_bytes: Option<u64>,
    rate_limit_key: Option<String>,
    minimum_interval_ms: Option<u32>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct NetResponseJson {
    status: u16,
    headers: Vec<(String, String)>,
    final_url: String,
    body: Vec<u8>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CookieJson {
    name: String,
    value: String,
    domain: String,
    path: Option<String>,
    secure: bool,
    http_only: bool,
    expires_at: Option<i64>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CookieSnapshotJson {
    header: Option<String>,
    cookies: Vec<CookieJson>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AssetInfoJson {
    path: String,
    #[serde(default)]
    mime_type: Option<String>,
    #[serde(default)]
    size: u64,
}

impl host::Host for HostState {
    fn log(&mut self, level: host::LogLevel, message: String) {
        let level_int = match level {
            host::LogLevel::Trace => 0,
            host::LogLevel::Debug => 1,
            host::LogLevel::Info => 2,
            host::LogLevel::Warn => 3,
            host::LogLevel::Error => 4,
        };
        let _ = self.with_env(|env, obj| {
            let jmsg = env.new_string(&message)?;
            env.call_method(
                obj,
                "log",
                "(ILjava/lang/String;)V",
                &[JValue::Int(level_int), JValue::Object(&jmsg)],
            )?;
            check_jni_exception(env)
        });
    }

    fn now_millis(&mut self) -> i64 {
        self.with_env(|env, obj| {
            let res = env.call_method(obj, "nowMillis", "()J", &[])?.j()?;
            check_jni_exception(env)?;
            Ok(res)
        })
        .unwrap_or(0)
    }

    fn random_bytes(&mut self, length: u32) -> Result<Vec<u8>, String> {
        self.with_env(|env, obj| {
            let res = env.call_method(obj, "randomBytes", "(I)[B", &[JValue::Int(length as i32)])?.l()?;
            check_jni_exception(env)?;
            let arr = JByteArray::from(res);
            Ok(env.convert_byte_array(arr)?)
        })
    }

    fn api_version(&mut self) -> u32 {
        2
    }

    fn locale(&mut self) -> String {
        self.with_env(|env, obj| {
            let res = env.call_method(obj, "locale", "()Ljava/lang/String;", &[])?.l()?;
            check_jni_exception(env)?;
            Ok(env.get_string(&JString::from(res))?.into())
        })
        .unwrap_or_else(|_| "en-US".to_string())
    }

    fn sleep_millis(&mut self, milliseconds: u32) -> Result<(), String> {
        self.with_env(|env, obj| {
            env.call_method(obj, "sleepMillis", "(J)V", &[JValue::Long(milliseconds as i64)])?;
            check_jni_exception(env)
        })
    }
}

impl net::Host for HostState {
    fn fetch(&mut self, request: net::Request) -> Result<net::Response, String> {
        let req_json = serde_json::to_string(&NetRequestJson {
            method: request.method,
            url: request.url,
            cookie_url: request.cookie_url,
            headers: request.headers,
            body: request.body,
            timeout_ms: request.timeout_ms,
            redirect_policy: request.redirect_policy,
            max_body_bytes: request.max_body_bytes,
            rate_limit_key: request.rate_limit_key,
            minimum_interval_ms: request.minimum_interval_ms,
        })
        .map_err(|e| e.to_string())?;

        let resp_json = self.with_env(|env, obj| {
            let jreq = env.new_string(&req_json)?;
            let res = env
                .call_method(
                    obj,
                    "netFetch",
                    "(Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jreq)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })?;

        let parsed: NetResponseJson = serde_json::from_str(&resp_json).map_err(|e| e.to_string())?;
        Ok(net::Response {
            status: parsed.status,
            headers: parsed.headers,
            final_url: parsed.final_url,
            body: parsed.body,
        })
    }

    fn fetch_many(
        &mut self,
        requests: Vec<net::Request>,
        concurrency: u16,
    ) -> Vec<Result<net::Response, String>> {
        if requests.is_empty() {
            return Vec::new();
        }
        let payload: Vec<NetRequestJson> = requests
            .into_iter()
            .map(|r| NetRequestJson {
                method: r.method,
                url: r.url,
                cookie_url: r.cookie_url,
                headers: r.headers,
                body: r.body,
                timeout_ms: r.timeout_ms,
                redirect_policy: r.redirect_policy,
                max_body_bytes: r.max_body_bytes,
                rate_limit_key: r.rate_limit_key,
                minimum_interval_ms: r.minimum_interval_ms,
            })
            .collect();
        let req_json = match serde_json::to_string(&payload) {
            Ok(j) => j,
            Err(e) => return vec![Err(e.to_string()); payload.len()],
        };
        let count = payload.len();
        let resp_json = match self.with_env(|env, obj| {
            let jreq = env.new_string(&req_json)?;
            let res = env
                .call_method(
                    obj,
                    "netFetchMany",
                    "(Ljava/lang/String;I)Ljava/lang/String;",
                    &[JValue::Object(&jreq), JValue::Int(concurrency as i32)],
                )?
                .l()?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        }) {
            Ok(j) => j,
            Err(e) => return vec![Err(e); count],
        };

        #[derive(Deserialize)]
        struct BatchItem {
            ok: Option<NetResponseJson>,
            err: Option<String>,
        }
        let items: Vec<BatchItem> = match serde_json::from_str(&resp_json) {
            Ok(v) => v,
            Err(e) => return vec![Err(e.to_string()); count],
        };
        items
            .into_iter()
            .map(|item| {
                if let Some(r) = item.ok {
                    Ok(net::Response {
                        status: r.status,
                        headers: r.headers,
                        final_url: r.final_url,
                        body: r.body,
                    })
                } else {
                    Err(item.err.unwrap_or_else(|| "Unknown fetch_many error".to_string()))
                }
            })
            .collect()
    }
}

impl store::Host for HostState {
    fn get(&mut self, namespace: String, key: String) -> Result<Option<String>, String> {
        self.with_env(|env, obj| {
            let jns = env.new_string(&namespace)?;
            let jkey = env.new_string(&key)?;
            let res = env
                .call_method(
                    obj,
                    "storeGet",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jns), JValue::Object(&jkey)],
                )?
                .l()?;
            check_jni_exception(env)?;
            if res.is_null() {
                Ok(None)
            } else {
                Ok(Some(env.get_string(&JString::from(res))?.into()))
            }
        })
    }

    fn set(&mut self, namespace: String, key: String, value_json: String) -> Result<(), String> {
        self.with_env(|env, obj| {
            let jns = env.new_string(&namespace)?;
            let jkey = env.new_string(&key)?;
            let jval = env.new_string(&value_json)?;
            env.call_method(
                obj,
                "storeSet",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&jns), JValue::Object(&jkey), JValue::Object(&jval)],
            )?;
            check_jni_exception(env)
        })
    }

    fn delete(&mut self, namespace: String, key: String) -> Result<(), String> {
        self.with_env(|env, obj| {
            let jns = env.new_string(&namespace)?;
            let jkey = env.new_string(&key)?;
            env.call_method(
                obj,
                "storeDelete",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&jns), JValue::Object(&jkey)],
            )?;
            check_jni_exception(env)
        })
    }

    fn list_entries(&mut self, namespace: String) -> Result<Vec<(String, String)>, String> {
        let json = self.with_env(|env, obj| {
            let jns = env.new_string(&namespace)?;
            let res = env
                .call_method(
                    obj,
                    "storeListEntries",
                    "(Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jns)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })?;
        serde_json::from_str(&json).map_err(|e| e.to_string())
    }
}

impl cookies::Host for HostState {
    fn get(&mut self, url: String) -> Result<cookies::Snapshot, String> {
        let json = self.with_env(|env, obj| {
            let jurl = env.new_string(&url)?;
            let res = env
                .call_method(
                    obj,
                    "cookiesGet",
                    "(Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jurl)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })?;
        let snap: CookieSnapshotJson = serde_json::from_str(&json).map_err(|e| e.to_string())?;
        Ok(cookies::Snapshot {
            header: snap.header,
            cookies: snap
                .cookies
                .into_iter()
                .map(|c| cookies::Cookie {
                    name: c.name,
                    value: c.value,
                    domain: c.domain,
                    path: c.path,
                    secure: c.secure,
                    http_only: c.http_only,
                    expires_at: c.expires_at,
                })
                .collect(),
        })
    }

    fn set(&mut self, url: String, items: Vec<cookies::Cookie>) -> Result<(), String> {
        let cookies_json = serde_json::to_string(
            &items
                .into_iter()
                .map(|c| CookieJson {
                    name: c.name,
                    value: c.value,
                    domain: c.domain,
                    path: c.path,
                    secure: c.secure,
                    http_only: c.http_only,
                    expires_at: c.expires_at,
                })
                .collect::<Vec<_>>(),
        )
        .map_err(|e| e.to_string())?;

        self.with_env(|env, obj| {
            let jurl = env.new_string(&url)?;
            let jcookies = env.new_string(&cookies_json)?;
            env.call_method(
                obj,
                "cookiesSet",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&jurl), JValue::Object(&jcookies)],
            )?;
            check_jni_exception(env)
        })
    }
}

impl webview::Host for HostState {
    fn open(&mut self, request_json: String) -> Result<String, String> {
        self.with_env(|env, obj| {
            let jreq = env.new_string(&request_json)?;
            let res = env
                .call_method(
                    obj,
                    "webviewOpen",
                    "(Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jreq)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })
    }

    fn extract(&mut self, request_json: String) -> Result<String, String> {
        self.with_env(|env, obj| {
            let jreq = env.new_string(&request_json)?;
            let res = env
                .call_method(
                    obj,
                    "webviewExtract",
                    "(Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jreq)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })
    }
}

impl assets::Host for HostState {
    fn list_assets(&mut self) -> Result<Vec<assets::AssetInfo>, String> {
        let json = self.with_env(|env, obj| {
            let res = env.call_method(obj, "listAssets", "()Ljava/lang/String;", &[])?.l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })?;
        let items: Vec<AssetInfoJson> = serde_json::from_str(&json).map_err(|e| e.to_string())?;
        Ok(items
            .into_iter()
            .map(|a| assets::AssetInfo {
                path: a.path,
                size: a.size,
                mime_type: a.mime_type,
            })
            .collect())
    }

    fn read(&mut self, path: String) -> Result<Vec<u8>, String> {
        self.with_env(|env, obj| {
            let jpath = env.new_string(&path)?;
            let res = env
                .call_method(obj, "readAsset", "(Ljava/lang/String;)[B", &[JValue::Object(&jpath)])?
                .l()?;
            check_jni_exception(env)?;
            Ok(env.convert_byte_array(JByteArray::from(res))?)
        })
    }
}

impl services::Host for HostState {
    fn available(&mut self) -> Vec<String> {
        self.with_env(|env, obj| {
            let res = env
                .call_method(obj, "availableServices", "()Ljava/lang/String;", &[])?
                .l()?;
            check_jni_exception(env)?;
            let json: String = env.get_string(&JString::from(res))?.into();
            Ok(serde_json::from_str::<Vec<String>>(&json)?)
        })
        .unwrap_or_default()
    }

    fn invoke(&mut self, service: String, request_json: String) -> Result<String, String> {
        self.with_env(|env, obj| {
            let jsrv = env.new_string(&service)?;
            let jreq = env.new_string(&request_json)?;
            let res = env
                .call_method(
                    obj,
                    "invokeService",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&jsrv), JValue::Object(&jreq)],
                )?
                .l()?;
            check_jni_exception(env)?;
            Ok(String::from(env.get_string(&JString::from(res))?))
        })
    }

    fn invoke_binary(
        &mut self,
        service: String,
        _request_json: String,
        _bytes: Vec<u8>,
    ) -> Result<services::BinaryResponse, String> {
        Err(format!("Binary service '{service}' is not registered"))
    }
}

struct InstanceHandle {
    store: Store<HostState>,
    bindings: Extension,
}

fn throw_runtime(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new("java/lang/RuntimeException", msg);
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeCreateEngine(
    mut env: JNIEnv,
    _class: JClass,
) -> jlong {
    let mut config = Config::new();
    config.wasm_component_model(true);
    match Engine::new(&config) {
        Ok(engine) => Box::into_raw(Box::new(engine)) as jlong,
        Err(e) => {
            throw_runtime(&mut env, &format!("Engine::new failed: {e}"));
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeDropEngine(
    _env: JNIEnv,
    _class: JClass,
    engine_ptr: jlong,
) {
    if engine_ptr != 0 {
        unsafe { drop(Box::from_raw(engine_ptr as *mut Engine)) };
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeLoadComponent(
    mut env: JNIEnv,
    _class: JClass,
    engine_ptr: jlong,
    wasm_bytes: JByteArray,
    cache_path: JString,
    callback: JObject,
) -> jlong {
    let engine = unsafe { &*(engine_ptr as *const Engine) };
    let cache_file: Option<String> = if cache_path.is_null() {
        None
    } else {
        env.get_string(&cache_path).ok().map(String::from)
    };

    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(e) => {
            throw_runtime(&mut env, &format!("get_java_vm failed: {e}"));
            return 0;
        }
    };
    let global_cb = match env.new_global_ref(callback) {
        Ok(r) => r,
        Err(e) => {
            throw_runtime(&mut env, &format!("new_global_ref failed: {e}"));
            return 0;
        }
    };

    let cached_component = cache_file
        .as_deref()
        .filter(|p| std::path::Path::new(p).is_file())
        .and_then(|p| unsafe { Component::deserialize_file(engine, p) }.ok());

    let component = match cached_component {
        Some(c) => c,
        None => {
            let bytes = match env.convert_byte_array(&wasm_bytes) {
                Ok(b) => b,
                Err(e) => {
                    throw_runtime(&mut env, &format!("convert_byte_array failed: {e}"));
                    return 0;
                }
            };
            let compiled = match Component::from_binary(engine, &bytes) {
                Ok(c) => c,
                Err(e) => {
                    throw_runtime(&mut env, &format!("Component::from_binary failed: {e}"));
                    return 0;
                }
            };
            if let Some(ref path) = cache_file {
                if let Some(parent) = std::path::Path::new(path).parent() {
                    let _ = std::fs::create_dir_all(parent);
                }
                if let Ok(serialized) = compiled.serialize() {
                    let tmp = format!("{path}.tmp");
                    if std::fs::write(&tmp, serialized).is_ok() {
                        let _ = std::fs::rename(&tmp, path);
                    }
                }
            }
            compiled
        }
    };

    let mut linker = Linker::new(engine);
    if let Err(e) = Extension::add_to_linker(&mut linker, |state: &mut HostState| state) {
        throw_runtime(&mut env, &format!("Extension::add_to_linker failed: {e}"));
        return 0;
    }

    let limits = StoreLimitsBuilder::new()
        .memory_size(256 * 1024 * 1024)
        .build();
    let mut store = Store::new(
        engine,
        HostState {
            jvm,
            callback: global_cb,
            limits,
        },
    );
    store.limiter(|s| &mut s.limits);

    let bindings = match Extension::instantiate(&mut store, &component, &linker) {
        Ok(b) => b,
        Err(e) => {
            throw_runtime(&mut env, &format!("Extension::instantiate failed: {e}"));
            return 0;
        }
    };

    Box::into_raw(Box::new(InstanceHandle { store, bindings })) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    instance_ptr: jlong,
) {
    let handle = unsafe { &mut *(instance_ptr as *mut InstanceHandle) };
    let res = handle
        .bindings
        .manatan_extensions_guest()
        .call_init(&mut handle.store);
    match res {
        Ok(Ok(())) => {}
        Ok(Err(msg)) => throw_runtime(&mut env, &msg),
        Err(e) => throw_runtime(&mut env, &format!("Wasm trap during init: {e}")),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeCallGuest(
    mut env: JNIEnv,
    _class: JClass,
    instance_ptr: jlong,
    export_name: JString,
    source_id: JString,
    request_json: JString,
) -> jstring {
    let handle = unsafe { &mut *(instance_ptr as *mut InstanceHandle) };
    let export: String = env.get_string(&export_name).unwrap().into();
    let sid: String = env.get_string(&source_id).unwrap().into();
    let req: String = env.get_string(&request_json).unwrap().into();

    let g = handle.bindings.manatan_extensions_guest();
    let store = &mut handle.store;
    let res = match export.as_str() {
        "filters" => g.call_filters(store, &sid, &req),
        "preferences" => g.call_preferences(store, &sid, &req),
        "home" => g.call_home(store, &sid, &req),
        "manga-list" => g.call_manga_list(store, &sid, &req),
        "manga-search" => g.call_manga_search(store, &sid, &req),
        "manga-details" => g.call_manga_details(store, &sid, &req),
        "manga-chapters" => g.call_manga_chapters(store, &sid, &req),
        "manga-pages" => g.call_manga_pages(store, &sid, &req),
        "manga-home" => g.call_manga_home(store, &sid, &req),
        "manga-item-url" => g.call_manga_item_url(store, &sid, &req),
        "manga-chapter-url" => g.call_manga_chapter_url(store, &sid, &req),
        "manga-handle-url" => g.call_manga_handle_url(store, &sid, &req),
        "manga-prepare-chapter" => g.call_manga_prepare_chapter(store, &sid, &req),
        "manga-resolve-page-image" => g.call_manga_resolve_page_image(store, &sid, &req),
        "manga-alternate-covers" => g.call_manga_alternate_covers(store, &sid, &req),
        "manga-related" => g.call_manga_related(store, &sid, &req),
        "manga-migrate" => g.call_manga_migrate(store, &sid, &req),
        other => {
            throw_runtime(&mut env, &format!("Unknown guest export: {other}"));
            return std::ptr::null_mut();
        }
    };

    match res {
        Ok(Ok(json)) => env.new_string(&json).unwrap().into_raw(),
        Ok(Err(msg)) => {
            throw_runtime(&mut env, &msg);
            std::ptr::null_mut()
        }
        Err(e) => {
            throw_runtime(&mut env, &format!("Wasm trap during {export}: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeDispatch(
    mut env: JNIEnv,
    _class: JClass,
    instance_ptr: jlong,
    source_id: JString,
    operation: JString,
    request_json: JString,
) -> jstring {
    let handle = unsafe { &mut *(instance_ptr as *mut InstanceHandle) };
    let sid: String = env.get_string(&source_id).unwrap().into();
    let op: String = env.get_string(&operation).unwrap().into();
    let req: String = env.get_string(&request_json).unwrap().into();

    let res = handle
        .bindings
        .manatan_extensions_guest()
        .call_dispatch(&mut handle.store, &sid, &op, &req);

    match res {
        Ok(Ok(json)) => env.new_string(&json).unwrap().into_raw(),
        Ok(Err(msg)) => {
            throw_runtime(&mut env, &msg);
            std::ptr::null_mut()
        }
        Err(e) => {
            throw_runtime(&mut env, &format!("Wasm trap during dispatch({op}): {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeProcessPageBytes(
    mut env: JNIEnv,
    _class: JClass,
    instance_ptr: jlong,
    source_id: JString,
    context_json: JString,
    bytes: jbyteArray,
    mime_type: JString,
) -> jstring {
    let handle = unsafe { &mut *(instance_ptr as *mut InstanceHandle) };
    let sid: String = env.get_string(&source_id).unwrap().into();
    let ctx: String = env.get_string(&context_json).unwrap().into();
    let raw_bytes = env
        .convert_byte_array(unsafe { JByteArray::from_raw(bytes) })
        .unwrap_or_default();
    let mime = if mime_type.is_null() {
        None
    } else {
        Some(String::from(env.get_string(&mime_type).unwrap()))
    };

    let res = handle
        .bindings
        .manatan_extensions_guest()
        .call_manga_process_page_bytes(
            &mut handle.store,
            &sid,
            &ctx,
            &raw_bytes,
            mime.as_deref(),
        );

    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct OutputJson {
        bytes: Vec<u8>,
        mime_type: Option<String>,
    }

    match res {
        Ok(Ok(Some(BinaryOutput { bytes, mime_type }))) => {
            let json = serde_json::to_string(&OutputJson { bytes, mime_type }).unwrap();
            env.new_string(&json).unwrap().into_raw()
        }
        Ok(Ok(None)) => std::ptr::null_mut(),
        Ok(Err(msg)) => {
            throw_runtime(&mut env, &msg);
            std::ptr::null_mut()
        }
        Err(e) => {
            throw_runtime(&mut env, &format!("Wasm trap during process_page_bytes: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_manatan_kit_runtime_WasmtimeJniRuntime_nativeDropInstance(
    _env: JNIEnv,
    _class: JClass,
    instance_ptr: jlong,
) {
    if instance_ptr != 0 {
        unsafe { drop(Box::from_raw(instance_ptr as *mut InstanceHandle)) };
    }
}
