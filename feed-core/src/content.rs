// Detail endpoints are decoded on demand. No unrequested post body crosses JNI.
use super::{access, text};
pub(crate) use serde_json::Value;

pub(super) fn list(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or(&[])
}
pub(super) fn string(v: &Value) -> &str {
    v.as_str().unwrap_or("")
}
pub(super) fn num(v: &Value) -> i64 {
    v.as_i64()
        .or_else(|| v.as_str()?.parse().ok())
        .or_else(|| v.as_f64().map(|n| n as i64))
        .unwrap_or_default()
}
fn id(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Number(n) => n.to_string(),
        _ => String::new(),
    }
}
fn flag(v: &Value) -> bool {
    v.as_bool() == Some(true)
}
fn https(v: &Value) -> &str {
    let url = string(v);
    if url.starts_with("https://") {
        url
    } else {
        ""
    }
}
fn signed(v: &Value, signature: &str) -> String {
    let url = https(v);
    if url.is_empty() || signature.is_empty() || url.contains(signature) {
        return url.into();
    }
    if signature.len() > 8192 || !signature.starts_with(['?', '&']) {
        return url.into();
    }
    let sep = if url.contains('?') { '&' } else { '?' };
    format!("{}{}{}", url, sep, &signature[1..])
}
fn len(out: &mut Vec<u8>, n: usize) {
    out.extend((n as u32).to_le_bytes());
}
fn rich_text(out: &mut Vec<u8>, item: &Value) {
    let raw = string(&item["content"]);
    let parsed = if raw.trim_start().starts_with('[') {
        serde_json::from_str::<Value>(raw).ok()
    } else {
        None
    };
    let doc = parsed.as_ref().unwrap_or(&Value::Null);
    text(out, doc[0].as_str().unwrap_or(raw));
    let styles = list(&doc[2]);
    len(out, styles.len().min(256));
    for style in styles.iter().take(256) {
        for i in 0..3 {
            out.extend((num(&style[i]) as i32).to_le_bytes())
        }
    }
    out.push(u8::from(string(&item["modificator"]) == "BLOCK_END"));
}

fn blocks(
    out: &mut Vec<u8>,
    items: &[Value],
    signature: &str,
    allowed: bool,
    live: bool,
) -> Option<()> {
    if items.len() > 4096 {
        return None;
    }
    len(out, items.len());
    for item in items {
        let kind = string(&item["type"]);
        let title = string(&item["title"]);
        match kind {
            "text" | "link" => {
                out.push(0);
                rich_text(out, item);
                text(
                    out,
                    if kind == "link" {
                        string(&item["url"])
                    } else {
                        ""
                    },
                );
            }
            "image" => {
                out.push(1);
                text(out, https(&item["url"]));
            }
            "smile" => {
                out.push(2);
                text(out, string(&item["name"]));
                let url = ["mediumUrl", "smallUrl", "largeUrl"]
                    .iter()
                    .map(|key| https(&item[*key]))
                    .find(|url| !url.is_empty())
                    .unwrap_or("");
                text(out, url);
            }
            "ok_stream" | "ok_video" if allowed => {
                let sources: Vec<_> = list(&item["playerUrls"])
                    .iter()
                    .filter_map(|s| {
                        let kind = string(&s["type"]).to_ascii_lowercase();
                        if kind.starts_with("live_playback") {
                            return None;
                        }
                        let url = https(&s["url"]);
                        (!url.is_empty()).then_some((kind, url))
                    })
                    .take(32)
                    .collect();
                if sources.is_empty() {
                    out.push(7);
                    text(out, kind);
                    continue;
                }
                out.push(3);
                let mut video_id = id(&item["id"]);
                if video_id.is_empty() {
                    video_id = id(&item["vid"])
                }
                text(out, &video_id);
                text(out, title);
                out.extend(num(&item["timeCode"]).clamp(0, 31_536_000).to_le_bytes());
                out.push(u8::from(live || kind == "ok_stream"));
                len(out, sources.len());
                for (name, url) in sources {
                    text(out, &name);
                    text(out, url)
                }
            }
            "audio_file" | "file" if allowed => {
                out.push(if kind == "audio_file" { 4 } else { 5 });
                text(out, title);
                text(out, &signed(&item["url"], signature));
                out.extend(num(&item["duration"]).max(0).to_le_bytes());
                out.extend(num(&item["size"]).max(0).to_le_bytes());
                text(out, string(&item["fileType"]));
            }
            "video" if allowed => {
                out.push(6);
                text(out, title);
                text(out, https(&item["url"]));
            }
            _ => {
                out.push(7);
                text(out, kind);
            }
        }
        if out.len() > super::MAX_BYTES * 2 {
            return None;
        }
    }
    Some(())
}

fn poll(out: &mut Vec<u8>, v: &Value) {
    let options = list(&v["options"]);
    let key = id(&v["id"]);
    if key.is_empty() || options.is_empty() {
        out.push(0);
        return;
    }
    out.push(1);
    text(out, &key);
    let title = v["title"].as_str().map(str::to_string).unwrap_or_else(|| {
        list(&v["title"])
            .iter()
            .filter_map(Value::as_str)
            .collect::<Vec<_>>()
            .join(" ")
    });
    text(out, &title);
    out.push(u8::from(flag(&v["isMultiple"])));
    out.push(u8::from(flag(&v["isFinished"])));
    out.extend(num(&v["counter"]).to_le_bytes());
    len(out, options.len().min(128));
    for option in options.iter().take(128) {
        let value = num(&option["id"]);
        out.extend(value.to_le_bytes());
        text(out, string(&option["text"]));
        out.extend(num(&option["counter"]).to_le_bytes());
        out.extend(num(&option["fraction"]).to_le_bytes());
        out.push(u8::from(list(&v["answer"]).iter().any(|a| num(a) == value)));
    }
}

fn comments(out: &mut Vec<u8>, v: &Value, replies: bool) -> Option<()> {
    let rows = list(&v["data"]);
    if rows.len() > 100 {
        return None;
    }
    out.push(u8::from(v["extra"]["isLast"] == false));
    len(out, rows.len());
    for row in rows {
        text(out, &id(&row["id"]));
        out.extend(num(&row["intId"]).to_le_bytes());
        text(out, string(&row["author"]["name"]));
        text(out, string(&row["replyToUser"]["name"]));
        out.extend(num(&row["createdAt"]).to_le_bytes());
        out.extend(num(&row["replyCount"]).to_le_bytes());
        blocks(out, list(&row["data"]), "", true, false)?;
        if replies {
            comments(out, &row["replies"], false)?
        }
    }
    Some(())
}

pub(super) fn payload(kind: i32, body: Value) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    match kind {
        3 | 4 => {
            if kind == 4 && !flag(&body["isOnline"]) {
                return None;
            }
            let key = id(&body["id"]);
            if key.is_empty() {
                return None;
            }
            text(&mut out, &key);
            text(&mut out, string(&body["title"]));
            let permitted = body["hasAccess"].as_bool();
            out.push(access(permitted));
            let allowed = permitted == Some(true);
            if allowed {
                poll(&mut out, &body["poll"])
            } else {
                out.push(0)
            }
            // Only a currently accessible broadcast can expose its public chat.
            if kind == 4 {
                let chat = allowed && flag(&body["hasChat"]);
                out.push(u8::from(chat));
                if chat {
                    for field in ["wsChatChannel", "wsStreamChannel"] {
                        let channel = string(&body[field]);
                        text(&mut out, if channel.len() <= 512 { channel } else { "" });
                    }
                }
            }
            let main = list(&body["data"]);
            let visible = if allowed && !main.is_empty() {
                main
            } else {
                list(&body["teaser"])
            };
            blocks(
                &mut out,
                visible,
                string(&body["signedQuery"]),
                allowed,
                kind == 4,
            )?;
        }
        6 => {
            let uid = id(&body["id"]);
            if uid.is_empty() {
                return None;
            }
            text(&mut out, &uid);
            text(&mut out, string(&body["blogUrl"]));
            text(&mut out, string(&body["name"]));
        }
        7 | 14 => {
            let keys = if kind == 7 {
                ["access_token", "refresh_token", "expires_in"]
            } else {
                ["accessToken", "refreshToken", "expiresAt"]
            };
            let token = body[keys[0]].as_str()?.trim();
            if token.is_empty() {
                return None;
            }
            text(&mut out, token);
            text(&mut out, string(&body[keys[1]]));
            out.extend(num(&body[keys[2]]).to_le_bytes());
        }
        9 | 10 => {
            let entries = if kind == 9 {
                list(&body["data"]["searchTags"])
            } else {
                list(&body["data"])
            };
            if body["extra"]["isLast"] == false {
                text(&mut out, &id(&body["extra"]["offset"]))
            } else {
                text(&mut out, "")
            }
            len(&mut out, entries.len().min(500));
            for e in entries.iter().take(500) {
                let t = if kind == 9 { &e["tag"] } else { e };
                text(&mut out, &id(&t["id"]));
                text(&mut out, string(&t["title"]));
            }
        }
        11 => {
            body.get("data")?.as_array()?;
            comments(&mut out, &body, true)?
        }
        12 => poll(&mut out, &body["data"]["poll"]),
        13 => {
            let challenge = &body["data"]["phoneCode"];
            text(&mut out, challenge["code"].as_str()?);
            text(&mut out, string(&challenge["sentTransport"]));
            out.extend(num(&challenge["expiresIn"]).to_le_bytes());
        }
        15 => {
            let entries = list(&body["data"]["notificationStandalone"]["events"]);
            len(&mut out, entries.len().min(100));
            for item in entries.iter().take(100) {
                text(&mut out, string(&item["blog"]["blogUrl"]));
                text(&mut out, string(&item["blog"]["title"]));
                text(&mut out, string(&item["type"]));
                out.extend(num(&item["eventTime"]).to_le_bytes());
                out.push(u8::from(flag(&item["isRead"])));
            }
        }
        16 => {
            text(&mut out, body["blogUrl"].as_str()?);
            text(&mut out, string(&body["title"]));
            text(&mut out, string(&body["owner"]["name"]));
            text(&mut out, https(&body["owner"]["avatarUrl"]));
        }
        _ => return None,
    }
    Some(out)
}
