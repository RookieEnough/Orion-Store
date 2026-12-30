use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, JNI_TRUE};
use jni::JNIEnv;
use regex::Regex;
use std::sync::OnceLock;

static DIRECT_MEDIA_DOMAINS: &[&str] = &[
    "i.giphy.com",
    "media.giphy.com",
    "media.tenor.com",
    "c.tenor.com",
    "i.imgur.com",
    "cdn.discordapp.com",
    "media.discordapp.net",
];

static IMAGE_EXTENSIONS: &[&str] = &[
    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".svg",
];

static HTTP_PREFIX_RE: OnceLock<Regex> = OnceLock::new();

fn get_http_prefix_re() -> &'static Regex {
    HTTP_PREFIX_RE.get_or_init(|| Regex::new(r"(?i)^https?://").unwrap())
}

fn is_domain_match(host: &str, domain: &str) -> bool {
    host == domain || host.ends_with(&format!(".{}", domain))
}

fn is_valid_image_url(url: &str) -> Result<(), &'static str> {
    let t = url.trim();
    if t.is_empty() {
        return Ok(());
    }
    if !get_http_prefix_re().is_match(t) {
        return Err("Link must start with http:// or https://");
    }

    let parsed = match url::Url::parse(t) {
        Ok(u) => u,
        Err(_) => return Err("Link is not a valid URL."),
    };

    let host = match parsed.host_str() {
        Some(h) => h.to_lowercase(),
        None => return Err("Link is not a valid URL."),
    };

    if host.starts_with("private-user") {
        return Err("Private-user links are not accepted. Use a public image link.");
    }

    let path = parsed.path().to_lowercase();
    let ends_with_ext = IMAGE_EXTENSIONS.iter().any(|ext| path.ends_with(ext));
    let is_direct_media = DIRECT_MEDIA_DOMAINS
        .iter()
        .any(|domain| is_domain_match(&host, domain));

    let is_play_lh = is_domain_match(&host, "googleusercontent.com") && path.starts_with("/play-lh");
    let is_raw_gh = host == "raw.githubusercontent.com"
        || host == "camo.githubusercontent.com"
        || host == "user-images.githubusercontent.com";
    let is_gh_asset =
        is_domain_match(&host, "github.com") && path.starts_with("/user-attachments/assets/");
    let is_gitlab_raw = (is_domain_match(&host, "gitlab.com")
        || is_domain_match(&host, "gitlab.io"))
        && path.contains("/-/raw/");
    let is_codeberg_raw = host == "codeberg.org" && path.contains("/raw/branch/");

    if ends_with_ext
        || is_direct_media
        || is_play_lh
        || is_raw_gh
        || is_gh_asset
        || is_gitlab_raw
        || is_codeberg_raw
    {
        Ok(())
    } else {
        Err("Only direct image/GIF links are accepted (png/jpg/webp/gif/bmp/avif/svg, direct Giphy/Tenor/Imgur/Discord media links, or GitHub/GitLab/Codeberg image links).")
    }
}

#[no_mangle]
pub extern "system" fn Java_com_orion_store_data_NativeCore_isNativeAvailable(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_orion_store_data_NativeCore_explainRejectedImageLink<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> JString<'local> {
    if url.is_null() {
        return JString::default();
    }
    let input: String = match env.get_string(&url) {
        Ok(s) => s.into(),
        Err(_) => return JString::default(),
    };

    match is_valid_image_url(&input) {
        Ok(()) => JString::default(),
        Err(reason) => env.new_string(reason).unwrap_or_default(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_orion_store_data_NativeCore_compareVersions<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    v1: JString<'local>,
    v2: JString<'local>,
) -> jint {
    let s1: String = match env.get_string(&v1) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    let s2: String = match env.get_string(&v2) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };

    if s1 == s2 {
        0
    } else if s1 > s2 {
        1
    } else {
        -1
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_image_url_validation() {
        assert!(is_valid_image_url("https://example.com/demo.gif").is_ok());
        assert!(is_valid_image_url("https://media.tenor.com/abc.gif").is_ok());
        assert!(is_valid_image_url("https://notrealwebsite.com/index.html").is_err());
    }
}
