// The same decoder serves TV and tablet. Only selected posts expose playable URLs.
use serde::Deserialize;
mod content;
use content::{payload, Value};

const MAX_BYTES: usize = 2_000_000;
const MAX_CARDS: usize = 100;

fn text(out: &mut Vec<u8>, value: &str) {
    out.extend((value.len() as u32).to_le_bytes());
    out.extend(value.as_bytes());
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Id {
    Text(String),
    Number(u64),
}
impl Id {
    fn into_string(self) -> String {
        match self {
            Self::Text(v) => v,
            Self::Number(v) => v.to_string(),
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Author {
    name: Option<String>,
    blog_url: Option<String>,
    avatar_url: Option<String>,
}
#[derive(Deserialize)]
struct Page<T> {
    data: T,
    extra: Option<Extra>,
}
#[derive(Deserialize)]
struct Feed {
    posts: Vec<Summary>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Extra {
    is_last: Option<bool>,
    offset: Option<Id>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Summary {
    id: Option<Id>,
    created_at: Option<i64>,
    user: Option<Author>,
    title: Option<String>,
    has_access: Option<bool>,
    data: Option<Vec<Thumbnail>>,
    teaser: Option<Vec<Thumbnail>>,
    is_online: Option<bool>,
    start_time: Option<i64>,
    publish_time: Option<i64>,
    is_template: Option<bool>,
    is_pinned: Option<bool>,
    tags: Option<Value>,
    count: Option<Value>,
    subscription_level: Option<Value>,
    is_liked: Option<bool>,
    #[serde(rename = "int_id")]
    numeric_id: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Thumbnail {
    #[serde(rename = "type")]
    kind: Option<String>,
    preview: Option<String>,
    default_preview: Option<String>,
    url: Option<String>,
    duration: Option<i64>,
}

fn cover(items: &[Thumbnail]) -> (&str, u8, i64) {
    let mut image = "";
    let mut kind = 0;
    let mut duration = 0;
    let mut poster = "";
    for item in items {
        match item.kind.as_deref() {
            Some("ok_video" | "ok_stream" | "video") => {
                let is_stream = item.kind.as_deref() == Some("ok_stream");
                if kind == 0 || kind == 4 || is_stream {
                    kind = 1;
                    duration = item.duration.unwrap_or_default().max(0);
                }
                if poster.is_empty() || is_stream {
                    if let Some(url) = item
                        .preview
                        .as_deref()
                        .filter(|s| !s.is_empty())
                        .or(item.default_preview.as_deref())
                        .filter(|s| !s.is_empty())
                    {
                        poster = url;
                    }
                }
            }
            Some("audio_file") if kind == 0 => {
                kind = 4;
                duration = item.duration.unwrap_or(0).max(0);
            }
            Some("image") if image.is_empty() => image = item.url.as_deref().unwrap_or(""),
            _ => {}
        }
    }
    (
        if poster.is_empty() { image } else { poster },
        kind,
        duration,
    )
}

fn access(flag: Option<bool>) -> u8 {
    match flag {
        Some(false) => 0,
        Some(true) => 1,
        None => 2,
    }
}

fn summaries(posts: Vec<Summary>, extra: Option<Extra>, live: bool) -> Option<Vec<u8>> {
    if posts.len() > MAX_CARDS {
        return None;
    }
    let next = extra
        .filter(|x| x.is_last == Some(false))
        .and_then(|x| x.offset.map(Id::into_string))
        .unwrap_or_default();
    let mut out = Vec::with_capacity(8 + posts.len() * 240);
    text(&mut out, &next);
    let pos = out.len();
    out.extend(0u32.to_le_bytes());
    let mut count = 0u32;
    for p in posts {
        if live && p.is_online != Some(true) && p.is_template != Some(true) {
            continue;
        }
        let Some(id) = p.id.map(Id::into_string).filter(|s| !s.trim().is_empty()) else {
            continue;
        };
        let author = p
            .user
            .as_ref()
            .and_then(|u| u.name.as_deref())
            .unwrap_or("");
        let blog = p
            .user
            .as_ref()
            .and_then(|u| u.blog_url.as_deref())
            .unwrap_or("");
        let items = match (p.has_access, p.data.as_deref()) {
            (Some(true), Some(items)) if !items.is_empty() => items,
            _ => p.teaser.as_deref().unwrap_or_default(),
        };
        let (mut poster, kind, duration) = cover(items);
        if poster.is_empty() && live {
            poster = cover(p.teaser.as_deref().unwrap_or_default()).0;
        }
        for value in [&id, p.title.as_deref().unwrap_or(""), author, blog, poster] {
            text(&mut out, value);
        }
        let timestamp = if live && p.is_online == Some(true) {
            p.start_time
                .filter(|t| *t > 0)
                .or(p.publish_time.filter(|t| *t > 0))
                .or(p.created_at)
                .unwrap_or_default()
        } else {
            p.publish_time
                .filter(|t| *t > 0)
                .or(p.start_time.filter(|t| *t > 0))
                .or(p.created_at)
                .unwrap_or_default()
        };
        out.extend(timestamp.to_le_bytes());
        out.push(access(p.has_access));
        out.push(if live {
            2
        } else if kind == 0 && !poster.is_empty() {
            5
        } else {
            kind
        });
        out.extend(duration.to_le_bytes());
        let counts = p.count.as_ref().unwrap_or(&Value::Null);
        let level = p.subscription_level.as_ref().unwrap_or(&Value::Null);
        let mut flags = u8::from(p.is_pinned == Some(true));
        flags |= u8::from(p.is_liked == Some(true)) << 1;
        flags |= u8::from(live && p.is_online != Some(true)) << 2;
        out.push(flags);
        out.extend(p.numeric_id.unwrap_or_default().to_le_bytes());
        for key in ["likes", "comments", "viewers"] {
            out.extend(content::num(&counts[key]).to_le_bytes());
        }
        text(&mut out, content::string(&level["name"]));
        out.extend(content::num(&level["currencyPrices"]["RUB"]).to_le_bytes());
        let tags = p.tags.as_ref().unwrap_or(&Value::Null);
        let title_list: Vec<_> = content::list(tags)
            .iter()
            .filter_map(|t| t["title"].as_str())
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .take(48)
            .collect();
        out.extend((title_list.len() as u32).to_le_bytes());
        for title in title_list {
            text(&mut out, title)
        }

        count += 1;
    }
    out[pos..pos + 4].copy_from_slice(&count.to_le_bytes());
    Some(out)
}

#[derive(Deserialize)]
struct Subscription {
    blog: Option<Blog>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Blog {
    blog_url: Option<String>,
    title: Option<String>,
    owner: Option<Author>,
}
#[derive(Deserialize)]
struct SubscriptionPage {
    data: Vec<Subscription>,
    offset: Option<u64>,
    total: Option<u64>,
}

fn subscriptions(page: SubscriptionPage) -> Option<Vec<u8>> {
    let items = page.data;
    if items.len() > MAX_CARDS {
        return None;
    }
    // This endpoint counts raw rows, including subscriptions without a visible blog.
    let next = page.offset.unwrap_or(0).checked_add(items.len() as u64)?;
    let mut out = Vec::new();
    if !items.is_empty() && page.total.is_some_and(|total| next < total) {
        text(&mut out, &next.to_string());
    } else {
        text(&mut out, "");
    }
    let count_pos = out.len();
    out.extend(0u32.to_le_bytes());
    let mut count = 0u32;
    for blog in items.into_iter().filter_map(|item| item.blog) {
        let Some(url) = blog.blog_url.filter(|s| !s.is_empty()) else {
            continue;
        };
        let author = blog
            .owner
            .as_ref()
            .and_then(|u| u.name.as_deref())
            .unwrap_or("");
        let image = blog
            .owner
            .as_ref()
            .and_then(|u| u.avatar_url.as_deref())
            .unwrap_or("");
        let title = blog
            .title
            .as_deref()
            .filter(|s| !s.is_empty())
            .unwrap_or(author);
        for s in [&url, title, author, &url, image] {
            text(&mut out, s)
        }
        out.extend(0i64.to_le_bytes());
        out.extend([1, 3]);
        out.extend([0; 57]); // duration, flags, numeric id, counts, level, price and tags
        count += 1;
    }
    out[count_pos..count_pos + 4].copy_from_slice(&count.to_le_bytes());
    Some(out)
}

fn decode(kind: i32, input: &[u8]) -> Option<Vec<u8>> {
    if input.is_empty() || input.len() > MAX_BYTES {
        return None;
    }
    match kind {
        0 => {
            let p: Page<Feed> = serde_json::from_slice(input).ok()?;
            summaries(p.data.posts, p.extra, false)
        }
        1 => {
            let p: Page<Vec<Summary>> = serde_json::from_slice(input).ok()?;
            summaries(p.data, p.extra, false)
        }
        2 => subscriptions(serde_json::from_slice(input).ok()?),

        5 => summaries(vec![serde_json::from_slice(input).ok()?], None, true),
        8 => {
            #[derive(Deserialize)]
            struct Results {
                #[serde(rename = "searchPosts")]
                posts: Vec<Hit>,
            }
            #[derive(Deserialize)]
            struct Hit {
                post: Option<Summary>,
            }
            let results: Page<Results> = serde_json::from_slice(input).ok()?;
            summaries(
                results
                    .data
                    .posts
                    .into_iter()
                    .filter_map(|hit| hit.post)
                    .collect(),
                results.extra,
                false,
            )
        }
        _ => payload(kind, serde_json::from_slice(input).ok()?),
    }
    .filter(|out| out.len() <= MAX_BYTES * 2)
}

#[cfg(target_os = "android")]
mod android {
    use super::MAX_BYTES;
    use std::{ffi::c_void, ptr};
    type J = *mut c_void;
    extern "C" {
        fn bytes_len(env: J, input: J) -> i32;
        fn read_bytes(env: J, input: J, buf: *mut u8, n: i32) -> i32;
        fn make_bytes(env: J, buf: *const u8, n: i32) -> J;
    }
    // Android passes a JNIEnv for the calling thread and one byte array.
    #[no_mangle]
    pub unsafe extern "system" fn Java_local_tv_client_Bridge_decode(
        env: J,
        _: J,
        kind: i32,
        input: J,
    ) -> J {
        if input.is_null() {
            return ptr::null_mut();
        }
        let n = bytes_len(env, input);
        if !(1..=MAX_BYTES as i32).contains(&n) {
            return ptr::null_mut();
        }
        let mut buf = vec![0u8; n as usize];
        if read_bytes(env, input, buf.as_mut_ptr(), n) != 0 {
            return ptr::null_mut();
        }
        let Some(out) = super::decode(kind, &buf) else {
            return ptr::null_mut();
        };
        make_bytes(env, out.as_ptr(), out.len() as i32)
    }
}

#[cfg(test)]
mod tests;
