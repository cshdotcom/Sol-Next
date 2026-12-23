//! Logged-in users can operate their own Dot, even without a managed model.
//! The worker only sees a pseudonymous workspace ID and an allowlisted action.
//! Models and payment are never invoked here. A lost poll never replays work.
use super::*;
use subtle::ConstantTimeEq;
use tokio::sync::{mpsc, oneshot};

const CAP: usize = 48;
const OFFLINE: &str = "dot_offline";
const LIMIT: u64 = 12;

struct Pending {
    owner: String,
    reply: oneshot::Sender<Value>,
}
pub(super) struct Broker {
    secret: Zeroizing<String>,
    send: mpsc::Sender<Value>,
    recv: tokio::sync::Mutex<mpsc::Receiver<Value>>,
    pending: Mutex<HashMap<String, Pending>>,
}
impl Broker {
    pub(super) fn new(secret: Zeroizing<String>) -> Self {
        let (send, recv) = mpsc::channel(CAP);
        Self {
            secret,
            send,
            recv: tokio::sync::Mutex::new(recv),
            pending: Mutex::default(),
        }
    }
    fn worker(&self, h: &HeaderMap) -> ApiResult<()> {
        let token = Zeroizing::new(auth::extract_bearer_token(h).ok_or_else(auth_error)?);
        if !bool::from(self.secret.as_bytes().ct_eq(token.as_bytes())) {
            return Err(auth_error());
        }
        Ok(())
    }
    async fn submit(&self, owner: String, command: Value) -> ApiResult<Value> {
        let job = random_token()?;
        let (reply, result) = oneshot::channel();
        {
            let mut all = self.pending.lock().map_err(|_| internal())?;
            if all.len() >= CAP || all.values().filter(|p| p.owner == owner).count() >= 3 {
                return Err(error(StatusCode::TOO_MANY_REQUESTS, "busy"));
            }
            all.insert(
                job.clone(),
                Pending {
                    owner: owner.clone(),
                    reply,
                },
            );
        }
        // Cancellation, disconnect and all return paths invalidate the reply slot.
        let _guard = Slot(self, job.clone());
        self.send
            .try_send(json!({"job":job,"tenant":owner,"command":command}))
            .map_err(|_| error(StatusCode::SERVICE_UNAVAILABLE, OFFLINE))?;
        tokio::time::timeout(Duration::from_secs(LIMIT), result)
            .await
            .ok()
            .and_then(|p| p.ok())
            .ok_or_else(|| error(StatusCode::GATEWAY_TIMEOUT, OFFLINE))
    }
    async fn take(&self) -> ApiResult<Value> {
        let mut recv = self.recv.lock().await;
        loop {
            let Some(cmd) = recv.recv().await else {
                return Err(internal());
            };
            let key = cmd["job"].as_str().ok_or_else(internal)?;
            if self
                .pending
                .lock()
                .map_err(|_| internal())?
                .contains_key(key)
            {
                return Ok(cmd);
            }
        }
    }
    fn finish(&self, body: Value) -> ApiResult<Json<Value>> {
        let job = body["job"].as_str().ok_or_else(invalid)?;
        let owner = body["tenant"].as_str().ok_or_else(invalid)?;
        let result = &body["result"];
        if !result["ok"].is_boolean() || job.len() != 64 {
            return Err(invalid());
        }
        let mut all = self.pending.lock().map_err(|_| internal())?;
        if !all.get(job).is_some_and(|p| p.owner == owner) {
            return Err(error(StatusCode::NOT_FOUND, "missing"));
        }
        let p = all.remove(job).ok_or_else(internal)?;
        let _ = p.reply.send(result.clone());
        Ok(Json(json!({"ok":true})))
    }
}
struct Slot<'a>(&'a Broker, String);
impl Drop for Slot<'_> {
    fn drop(&mut self) {
        if let Ok(mut pending) = self.0.pending.lock() {
            pending.remove(&self.1);
        }
    }
}
fn allowed(c: &Value) -> bool {
    let Some(m) = c.as_object() else { return false };
    let text = |k: &str, n: usize| {
        m.get(k).and_then(Value::as_str).is_some_and(|s| {
            (k == "instructions" || !s.trim().is_empty())
                && s.chars().count() <= n
                && !s.contains('\0')
        })
    };
    let id = || {
        m.get("id")
            .and_then(Value::as_str)
            .is_some_and(|s| uuid::Uuid::parse_str(s).is_ok_and(|id| id.to_string() == s))
    };
    match c["op"].as_str().unwrap_or("") {
        "state" => m.len() == 1,
        "profile" => m.len() == 3 && text("name", 28) && text("instructions", 1200),
        "begin" => m.len() == 3 && id() && text("text", 4000),
        "finish" => m.len() == 3 && id() && text("answer", 12000),
        "cancel" | "done" | "forget" => m.len() == 2 && id(),
        _ => false,
    }
}
pub(super) async fn app(
    State(s): State<AppState>,
    h: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let id = signed_in(&s, &h).await?;
    throttle(&s, &id.uid, "dot_ops", 20., 2.)?;
    if !allowed(&body) {
        return Err(invalid());
    }
    let cfg = enabled(&s)?;
    let hub = cfg.dot.as_ref().ok_or_else(internal)?;
    let owner = cfg.derive("dot-workspace-v1", &id.subject).to_string();
    let result = hub.submit(owner, body).await?;
    // Sessions can be revoked while a job is in flight.
    let fresh = signed_in(&s, &h).await?;
    if fresh.subject != id.subject {
        return Err(auth_error());
    }
    Ok(Json(result))
}
pub(super) async fn poll(State(s): State<AppState>, h: HeaderMap) -> ApiResult<Json<Value>> {
    let cfg = enabled(&s)?;
    let hub = cfg.dot.as_ref().ok_or_else(auth_error)?;
    hub.worker(&h)?;
    match tokio::time::timeout(Duration::from_secs(24), hub.take()).await {
        Ok(result) => Ok(Json(result?)),
        Err(_) => Ok(Json(json!({"idle":true}))),
    }
}
pub(super) async fn finish(
    State(s): State<AppState>,
    h: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Json<Value>> {
    let cfg = enabled(&s)?;
    let hub = cfg.dot.as_ref().ok_or_else(auth_error)?;
    hub.worker(&h)?;
    hub.finish(body)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn commands_do_not_accept_user_supplied_identity_or_tools() {
        let id = uuid::Uuid::new_v4().to_string();
        assert!(allowed(&json!({"op":"begin","id":id,"text":"hello"})));
        assert!(allowed(
            &json!({"op":"profile","name":"Dot","instructions":""})
        ));
        for c in [
            json!({"op":"begin","id":id,"text":"hi","tenant":"wrong"}),
            json!({"op":"state","key":"client-provided"}),
            json!({"op":"exec"}),
            json!({"op":"forget","id":".."}),
            json!({"op":"begin","id":id,"text":"一".repeat(4001)}),
        ] {
            assert!(!allowed(&c));
        }
    }
    #[tokio::test]
    async fn answer_cannot_cross_accounts_or_be_delivered_twice() {
        let b = Arc::new(Broker::new(Zeroizing::new("test".repeat(16))));
        let a = b.clone();
        let t = tokio::spawn(async move { a.submit("a".into(), json!({"op":"state"})).await });
        let cmd = b.take().await.unwrap();
        assert_eq!(cmd["tenant"], "a");
        let mut answer = json!({"job":cmd["job"],"tenant":"b","result":{"ok":true}});
        assert!(b.finish(answer.clone()).is_err());
        answer["tenant"] = json!("a");
        assert!(b.finish(answer.clone()).is_ok());
        assert!(b.finish(answer).is_err());
        assert_eq!(t.await.unwrap().unwrap(), json!({"ok":true}));
        assert!(b.pending.lock().unwrap().is_empty());
    }
    #[tokio::test]
    async fn cancelled_jobs_are_removed_before_worker_dispatch() {
        let b = Arc::new(Broker::new(Zeroizing::new("test".repeat(16))));
        assert!(b.worker(&HeaderMap::new()).is_err());
        let a = b.clone();
        let t = tokio::spawn(async move { a.submit("gone".into(), json!({"op":"state"})).await });
        tokio::task::yield_now().await;
        t.abort();
        let _ = t.await;
        assert!(b.pending.lock().unwrap().is_empty());
        assert!(
            tokio::time::timeout(Duration::from_millis(50), b.take())
                .await
                .is_err()
        );
    }
}
