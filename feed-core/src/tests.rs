use super::*;
use serde_json::json;

fn sample() -> serde_json::Value {
    json!({"id":"p","createdAt":42,"title":null,"user":{"name":"Имя","blogUrl":"test"},
        "data":[{"type":"ok_video","preview":"private","playerUrls":[{"type":"hls","url":"https://example.invalid/private"}]}],
        "teaser":[{"type":"image","url":"teaser"}]})
}
#[test]
fn access_controls_posters_and_sources() {
    for flag in [None, Some(false), Some(true)] {
        let mut p = sample();
        if let Some(v) = flag {
            p["hasAccess"] = v.into()
        }
        let data = json!({"data":{"posts":[p]}}).to_string();
        let list = decode(0, data.as_bytes()).unwrap();
        let full = decode(3, p.to_string().as_bytes()).unwrap();
        assert_eq!(list.windows(7).any(|s| s == b"private"), flag == Some(true));
        assert_eq!(list.windows(6).any(|s| s == b"teaser"), flag != Some(true));
        assert_eq!(full.windows(7).any(|s| s == b"private"), flag == Some(true));
    }
}
#[test]
fn pagination_and_bad_neighbor() {
    let p = json!({"data":{"posts":[{"id":""},sample()]},"extra":{"offset":"next","isLast":false}});
    let out = decode(0, p.to_string().as_bytes()).unwrap();
    assert_eq!(&out[..12], b"\x04\0\0\0next\x01\0\0\0");
    assert_eq!(&out[12..21], b"\x01\0\0\0p\0\0\0\0");
    assert_eq!(&out[21..25], &6u32.to_le_bytes());
}
#[test]
fn empty_is_distinct_from_bad_data() {
    assert_eq!(decode(0, br#"{"data":{"posts":[]}}"#), Some(vec![0; 8]));
    for raw in [b"{}".as_slice(), b"{", b"", &[255], &vec![0; MAX_BYTES + 1]] {
        assert!(decode(0, raw).is_none())
    }
    let p = json!({"data":{"posts":vec![sample();MAX_CARDS+1]}});
    assert!(decode(0, p.to_string().as_bytes()).is_none())
}
#[test]
fn live_cannot_reuse_dvr_or_offline_sources() {
    let mut p = sample();
    p["isOnline"] = true.into();
    p["hasAccess"] = true.into();
    p["data"][0]["type"] = "ok_stream".into();
    p["data"][0]["playerUrls"] = json!([
        {"type":"live_playback_hls","url":"https://example.invalid/dvr"},
        {"type":"live_hls","url":"https://example.invalid/edge"}]);
    let out = decode(4, p.to_string().as_bytes()).unwrap();
    assert!(out.ends_with(b"/edge"));
    assert!(!out.windows(4).any(|v| v == b"/dvr"));
    p["isOnline"] = false.into();
    assert!(decode(4, p.to_string().as_bytes()).is_none())
}

#[test]
fn boosty_stream_scheduled_online_and_post_ok_stream() {
    // 1. Scheduled stream before start: decode(5) marks scheduled with teaser poster and publishTime
    let scheduled = json!({
        "id": "sched-1",
        "title": "Upcoming stream",
        "isOnline": false,
        "isTemplate": true,
        "hasAccess": true,
        "publishTime": 1797708000,
        "createdAt": 1797692717,
        "data": [],
        "teaser": [{"type": "image", "url": "https://example.invalid/cover"}],
        "user": {"name": "Author", "blogUrl": "author"}
    });
    let sched_bytes = scheduled.to_string();
    let card_out = decode(5, sched_bytes.as_bytes()).unwrap();
    assert!(card_out
        .windows(27)
        .any(|w| w == b"https://example.invalid/cov"));
    // Verify created timestamp (1797708000) is present as LE i64
    assert!(card_out
        .windows(8)
        .any(|w| w == 1797708000i64.to_le_bytes()));
    // Check scheduled flag (bit 2 = 4): immediately after created(8) + access(1) + kind(1)
    let ts_pos = card_out
        .windows(8)
        .position(|w| w == 1797708000i64.to_le_bytes())
        .unwrap();
    assert_eq!(card_out[ts_pos + 9], 2); // Kind::LIVE
    assert_ne!(card_out[ts_pos + 18] & 4, 0); // scheduled bit
    assert!(decode(4, sched_bytes.as_bytes()).is_none());

    // 2. Online stream: decode(5) prefers startTime and clears scheduled bit; decode(4) emits only live_dash + live_hls
    let online = json!({
        "id": "live-1",
        "title": "Live now",
        "isOnline": true,
        "isTemplate": false,
        "hasAccess": true,
        "startTime": 1797707683,
        "publishTime": 1797708000,
        "createdAt": 1797692717,
        "data": [{
            "type": "ok_stream",
            "vid": "98765432101234",
            "title": "Live",
            "playerUrls": [
                {"type": "high", "url": ""},
                {"type": "live_dash", "url": "https://example.invalid/dash"},
                {"type": "live_playback_hls", "url": "https://example.invalid/dvr.m3u8"},
                {"type": "live_hls", "url": "https://example.invalid/live.m3u8"}
            ]
        }],
        "user": {"name": "Author", "blogUrl": "author"}
    });
    let online_bytes = online.to_string();
    let live_card = decode(5, online_bytes.as_bytes()).unwrap();
    let live_ts_pos = live_card
        .windows(8)
        .position(|w| w == 1797707683i64.to_le_bytes())
        .unwrap();
    assert_eq!(live_card[live_ts_pos + 18] & 4, 0); // not scheduled
    let live_detail = decode(4, online_bytes.as_bytes()).unwrap();
    assert!(live_detail.windows(14).any(|w| w == b"98765432101234"));
    assert!(live_detail.windows(9).any(|w| w == b"live_dash"));
    assert!(live_detail.windows(8).any(|w| w == b"live_hls"));
    assert!(!live_detail.windows(17).any(|w| w == b"live_playback_hls"));

    // 3. Regular feed post embedding ok_stream must NOT get kind == 2 (Kind::LIVE)
    let feed = json!({
        "data": {
            "posts": [{
                "id": "post-1",
                "title": "Embedded stream",
                "hasAccess": true,
                "createdAt": 1797700000,
                "data": [{"type": "ok_stream", "preview": "https://example.invalid/p"}],
                "user": {"name": "Author", "blogUrl": "author"}
            }]
        }
    });
    let feed_out = decode(0, feed.to_string().as_bytes()).unwrap();
    let post_ts_pos = feed_out
        .windows(8)
        .position(|w| w == 1797700000i64.to_le_bytes())
        .unwrap();
    assert_eq!(feed_out[post_ts_pos + 9], 1); // Kind::VIDEO, NOT Kind::LIVE (2)
}

#[test]
fn subscriptions_count_raw_rows_and_use_top_level_offset() {
    let page = json!({
        "offset":100, "total":150,
        "data":[{},{"blog":{"blogUrl":"demo"}}]
    });
    let out = decode(2, page.to_string().as_bytes()).unwrap();
    assert_eq!(&out[..11], b"\x03\0\0\x00102\x01\0\0\0");
    assert_eq!(&out[11..19], b"\x04\0\0\0demo");

    let end = json!({"offset":102,"total":103,"data":[{"blog":{"blogUrl":"demo"}}]});
    let last = decode(2, end.to_string().as_bytes()).unwrap();
    assert_eq!(&last[..8], b"\0\0\0\0\x01\0\0\0");
    assert_eq!(&out[11..], &last[8..]);
    for body in [r#"{"data":[],"offset":5,"total":100}"#, r#"{"data":[]}"#] {
        assert_eq!(decode(2, body.as_bytes()), Some(vec![0; 8]));
    }
}

#[test]
fn only_active_permitted_streams_with_chat_have_public_channel_names() {
    for (access, has_chat) in [(true, true), (false, true), (true, false)] {
        let stream = json!({"id":"l","isOnline":true,"hasAccess":access,"hasChat":has_chat,
            "wsChatChannel":"audience","wsStreamChannel":"liveInfo","wsChatChannelPrivate":"privateRoom"});
        let raw = stream.to_string();
        let out = decode(4, raw.as_bytes()).unwrap();
        assert_eq!(out[11], u8::from(access && has_chat));
        assert_eq!(out.windows(8).any(|s| s == b"audience"), access && has_chat);
        assert_eq!(out.windows(8).any(|s| s == b"liveInfo"), access && has_chat);
        assert!(!out.windows(11).any(|s| s == b"privateRoom"));
        let post = decode(3, raw.as_bytes()).unwrap();
        assert!(!post.windows(8).any(|s| s == b"audience"));
    }
}
