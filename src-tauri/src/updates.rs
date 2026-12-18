use semver::Version;

fn newer(current: &Version, tag: &str) -> Result<bool, String> {
    let release = Version::parse(tag.strip_prefix('v').unwrap_or(tag))
        .map_err(|_| "Invalid release version".to_string())?;
    Ok(release.pre.is_empty() && release.cmp_precedence(current).is_gt())
}

#[tauri::command]
pub fn has_update(app: tauri::AppHandle, tag: String) -> Result<bool, String> {
    newer(&app.package_info().version, &tag)
}

#[tauri::command]
pub fn open_release() -> Result<(), String> {
    open::that("https://github.com/istvikoo/adb-remote/releases/latest")
        .map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_newer_stable_versions() {
        let current = Version::new(0, 2, 0);
        assert!(newer(&current, "v0.10.0").unwrap());
        assert!(newer(&current, "0.2.1").unwrap());
        for tag in ["v0.1.9", "v0.2.0", "0.2.0+build", "v0.3.0-beta.1"] {
            assert!(!newer(&current, tag).unwrap());
        }
        assert!(newer(&current, "latest").is_err());
    }
}
