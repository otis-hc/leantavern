//! Import and export adapters for the portable JSON formats of cards, lorebooks and presets.

use crate::api::Role;
use crate::config::SETTINGS;
use crate::error::{Error, Result};
use crate::model::{Character, Logic, LoreEntry, Persona, Position, Source};
use crate::picture;
use crate::store::{Owner, Store};
use base64ct::{Base64, Encoding};
use serde_json::{Map, Value, json};

const MAX_NAME: usize = 200;
const MAX_ENTRIES: usize = 100_000;
const MAX_DOCUMENT: usize = 16 << 20;
const PRESETS: &str = "openai.presets";
pub(crate) const PNG_SIGNATURE: &[u8; 8] = b"\x89PNG\r\n\x1a\n";

pub(crate) fn import_character(store: &Store, (document, avatar): Document) -> Result<Value> {
    let source = document.get("data").unwrap_or(&document);
    let mut character: Character = serde_json::from_value(source.clone())
        .map_err(|error| Error::Invalid(format!("invalid character card: {error}")))?;
    character.id = 0;
    character.world = 0;
    character.fav = false;
    if character.name.trim().is_empty() {
        return Err(Error::Invalid("character card has no name".into()));
    }
    validate_name(&character.name)?;
    if let Some(depth) = source.pointer("/extensions/depth_prompt") {
        character.depth_prompt = serde_json::from_value(depth.clone())
            .map_err(|error| Error::Invalid(format!("invalid depth prompt: {error}")))?;
    }
    let embedded = import_character_book(source.get("character_book"))?;
    let id = store.atomic(|| {
        if !embedded.is_empty() {
            character.world =
                store.import_lorebook(&format!("{} Lorebook", character.name), &embedded)?;
        }
        let id = store.save_character(&character)?;
        if let Some(image) = &avatar {
            store.set_avatar(Owner::Character, id, Some(image))?;
        }
        Ok(id)
    })?;
    Ok(json!(id))
}

pub(crate) fn export_character(store: &Store, args: &Value) -> Result<Vec<u8>> {
    let (id, format) = export_args(args)?;
    let character = store.character(id)?;
    let mut data = serde_json::to_value(&character)?;
    let object = data
        .as_object_mut()
        .ok_or_else(|| Error::Invalid("character is not an object".into()))?;
    for key in ["id", "world", "fav", "depth_prompt"] {
        object.remove(key);
    }
    // Creator names can identify the local user. The portable field remains for V2 compatibility.
    object.insert("creator".into(), Value::String(String::new()));
    object.insert(
        "extensions".into(),
        json!({"depth_prompt": character.depth_prompt}),
    );
    if character.world != 0 {
        object.insert(
            "character_book".into(),
            export_character_book(store, character.world, &character.name)?,
        );
    }
    let card = json!({"spec": "chara_card_v2", "spec_version": "2.0", "data": data});
    encode_document(
        format,
        &card,
        store.avatar(Owner::Character, id, false)?.as_deref(),
        "chara",
    )
}

pub(crate) fn import_persona(store: &Store, (document, avatar): Document) -> Result<Value> {
    let source = document.get("data").unwrap_or(&document);
    let mut persona = if document.get("spec").and_then(Value::as_str) == Some("chara_card_v2") {
        Persona {
            name: text(source, "name"),
            description: text(source, "description"),
            ..Default::default()
        }
    } else {
        serde_json::from_value::<Persona>(source.clone())
            .map_err(|error| Error::Invalid(format!("invalid persona: {error}")))?
    };
    persona.id = 0;
    persona.lorebook = 0;
    persona.characters.clear();
    if persona.name.trim().is_empty() {
        return Err(Error::Invalid("persona has no name".into()));
    }
    validate_name(&persona.name)?;
    let id = store.atomic(|| {
        let id = store.save_persona(&persona)?;
        if let Some(image) = &avatar {
            store.set_avatar(Owner::Persona, id, Some(image))?;
        }
        Ok(id)
    })?;
    Ok(json!(id))
}

pub(crate) fn export_persona(store: &Store, args: &Value) -> Result<Vec<u8>> {
    let (id, format) = export_args(args)?;
    let mut persona = store
        .persona(id)?
        .ok_or_else(|| Error::Invalid("no such persona".into()))?;
    persona.id = 0;
    persona.lorebook = 0;
    persona.characters.clear();
    let document = json!({"spec": "persona_v1", "spec_version": "1.0", "data": persona});
    encode_document(
        format,
        &document,
        store.avatar(Owner::Persona, id, false)?.as_deref(),
        "chara",
    )
}

/// A card, and for a PNG its image, re-encoded without the metadata.
pub(crate) type Document = (Value, Option<picture::Clean>);

/// Parses a card. Decoding its image is slow: done before the database is locked.
pub(crate) fn document(bytes: &[u8]) -> Result<Document> {
    if bytes.len() > MAX_DOCUMENT {
        return Err(Error::Invalid("document is larger than 16 MiB".into()));
    }
    if bytes.starts_with(PNG_SIGNATURE) {
        let encoded = png_text(bytes, &["ccv3"])?
            .or(png_text(bytes, &["chara"])?)
            .ok_or_else(|| Error::Invalid("PNG has no character metadata".into()))?;
        let mut decoded = vec![0_u8; (encoded.len() / 4).saturating_mul(3)];
        let length = Base64::decode(encoded, &mut decoded)
            .map_err(|_| Error::Invalid("PNG character metadata is not valid base64".into()))?
            .len();
        decoded.truncate(length);
        let value = serde_json::from_slice(&decoded)
            .map_err(|error| Error::Invalid(format!("invalid PNG metadata: {error}")))?;
        Ok((value, Some(picture::sanitize(bytes)?)))
    } else {
        let value = serde_json::from_slice(bytes)
            .map_err(|error| Error::Invalid(format!("invalid JSON document: {error}")))?;
        Ok((value, None))
    }
}

fn export_args(args: &Value) -> Result<(i64, &str)> {
    let id = args
        .get("id")
        .and_then(Value::as_i64)
        .ok_or_else(|| Error::Invalid("missing id".into()))?;
    let format = args.get("format").and_then(Value::as_str).unwrap_or("json");
    if !matches!(format, "json" | "png") {
        return Err(Error::Invalid("format must be json or png".into()));
    }
    Ok((id, format))
}

fn encode_document(
    format: &str,
    document: &Value,
    image: Option<&[u8]>,
    keyword: &str,
) -> Result<Vec<u8>> {
    let json = serde_json::to_vec_pretty(document)?;
    if format == "json" {
        return Ok(json);
    }
    let png = image
        .filter(|data| data.starts_with(PNG_SIGNATURE))
        .unwrap_or(BLANK_PNG);
    png_clean(png, keyword, &Base64::encode_string(&json))
}

fn png_text<'a>(png: &'a [u8], keywords: &[&str]) -> Result<Option<&'a [u8]>> {
    let mut at = PNG_SIGNATURE.len();
    while let Some(chunk) = png_chunk(png, at)? {
        if chunk.kind == b"tEXt"
            && let Some(zero) = chunk.data.iter().position(|byte| *byte == 0)
        {
            let (key, value) = chunk.data.split_at(zero);
            if keywords
                .iter()
                .any(|wanted| key.eq_ignore_ascii_case(wanted.as_bytes()))
            {
                return Ok(value.get(1..));
            }
        }
        if chunk.kind == b"IEND" {
            return Ok(None);
        }
        at = chunk.end;
    }
    Err(Error::Invalid("PNG has no complete IEND chunk".into()))
}

/// The PNG's critical chunks and transparency only, with a `keyword` text chunk.
fn png_clean(png: &[u8], keyword: &str, text: &str) -> Result<Vec<u8>> {
    let extra = keyword.len().saturating_add(text.len());
    let mut output = Vec::with_capacity(png.len().saturating_add(extra).saturating_add(32));
    output.extend_from_slice(PNG_SIGNATURE);
    let mut at = PNG_SIGNATURE.len();
    while let Some(chunk) = png_chunk(png, at)? {
        if chunk.kind == b"IEND" {
            let mut payload =
                Vec::with_capacity(keyword.len().saturating_add(text.len()).saturating_add(1));
            payload.extend_from_slice(keyword.as_bytes());
            payload.push(0);
            payload.extend_from_slice(text.as_bytes());
            write_chunk(&mut output, *b"tEXt", &payload)?;
        }
        let critical = chunk.kind.first().is_some_and(|byte| byte & 0x20 == 0);
        if critical || chunk.kind == b"tRNS" {
            output.extend_from_slice(
                png.get(at..chunk.end)
                    .ok_or_else(|| Error::Invalid("bad PNG chunk".into()))?,
            );
        }
        if chunk.kind == b"IEND" {
            return Ok(output);
        }
        at = chunk.end;
    }
    Err(Error::Invalid("PNG has no complete IEND chunk".into()))
}

pub(crate) struct PngChunk<'a> {
    pub(crate) kind: &'a [u8],
    pub(crate) data: &'a [u8],
    pub(crate) end: usize,
}

pub(crate) fn png_chunk(png: &[u8], at: usize) -> Result<Option<PngChunk<'_>>> {
    let header_end = at
        .checked_add(8)
        .ok_or_else(|| Error::Invalid("bad PNG chunk".into()))?;
    let Some(header) = png.get(at..header_end) else {
        return Ok(None);
    };
    let (length, kind) = header.split_at(4);
    let length = u32::from_be_bytes(
        length
            .try_into()
            .map_err(|_| Error::Invalid("bad PNG".into()))?,
    );
    let length =
        usize::try_from(length).map_err(|_| Error::Invalid("PNG chunk is too large".into()))?;
    let data_end = header_end
        .checked_add(length)
        .ok_or_else(|| Error::Invalid("bad PNG chunk".into()))?;
    let end = data_end
        .checked_add(4)
        .ok_or_else(|| Error::Invalid("bad PNG chunk".into()))?;
    let data = png
        .get(header_end..data_end)
        .ok_or_else(|| Error::Invalid("truncated PNG".into()))?;
    if png.get(data_end..end).is_none() {
        return Err(Error::Invalid("truncated PNG".into()));
    }
    Ok(Some(PngChunk { kind, data, end }))
}

pub(crate) fn write_chunk(output: &mut Vec<u8>, kind: [u8; 4], data: &[u8]) -> Result<()> {
    let length = u32::try_from(data.len())
        .map_err(|_| Error::Invalid("PNG metadata is too large".into()))?;
    output.extend_from_slice(&length.to_be_bytes());
    output.extend_from_slice(&kind);
    output.extend_from_slice(data);
    let mut crc = 0xffff_ffff_u32;
    for byte in kind.iter().chain(data) {
        crc ^= u32::from(*byte);
        for _ in 0..8 {
            crc = if crc & 1 == 0 {
                crc >> 1
            } else {
                (crc >> 1) ^ 0xedb8_8320
            };
        }
    }
    output.extend_from_slice(&(!crc).to_be_bytes());
    Ok(())
}

fn text(value: &Value, key: &str) -> String {
    value
        .get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned()
}

fn import_character_book(book: Option<&Value>) -> Result<Vec<LoreEntry>> {
    let Some(entries) = book
        .and_then(|value| value.get("entries"))
        .and_then(Value::as_array)
    else {
        return Ok(Vec::new());
    };
    if entries.len() > MAX_ENTRIES {
        return Err(Error::Invalid(
            "character lorebook has too many entries".into(),
        ));
    }
    entries
        .iter()
        .map(|entry| {
            let source = entry
                .as_object()
                .ok_or_else(|| Error::Invalid("character lore entry must be an object".into()))?;
            let extensions = source.get("extensions").and_then(Value::as_object);
            let mut converted = Map::new();
            for (fields, from) in [
                (&BOOK_FIELDS[..], Some(source)),
                (&BOOK_EXTENSIONS, extensions),
            ] {
                for (book, lore) in fields {
                    if let Some(value) = from.and_then(|object| object.get(*book)) {
                        converted.insert((*lore).into(), value.clone());
                    }
                }
            }
            if let Some(enabled) = source.get("enabled").and_then(Value::as_bool) {
                converted.insert("disable".into(), json!(!enabled));
            }
            import_entry(&Value::Object(converted))
        })
        .collect()
}

/// A `character_book` entry's fields, by the lorebook field each one is: the card's name first.
const BOOK_FIELDS: [(&str, &str); 7] = [
    ("keys", "key"),
    ("secondary_keys", "keysecondary"),
    ("comment", "comment"),
    ("content", "content"),
    ("constant", "constant"),
    ("selective", "selective"),
    ("insertion_order", "order"),
];

/// The entry's `extensions`, named as `SillyTavern` reads and writes them.
const BOOK_EXTENSIONS: [(&str, &str); 28] = [
    ("position", "position"),
    ("depth", "depth"),
    ("role", "role"),
    ("probability", "probability"),
    ("scan_depth", "scanDepth"),
    ("case_sensitive", "caseSensitive"),
    ("match_whole_words", "matchWholeWords"),
    ("display_index", "displayIndex"),
    ("selectiveLogic", "selectiveLogic"),
    ("outlet_name", "outletName"),
    ("group", "group"),
    ("group_override", "groupOverride"),
    ("group_weight", "groupWeight"),
    ("use_group_scoring", "useGroupScoring"),
    ("sticky", "sticky"),
    ("cooldown", "cooldown"),
    ("delay", "delay"),
    ("exclude_recursion", "excludeRecursion"),
    ("prevent_recursion", "preventRecursion"),
    ("delay_until_recursion", "delayUntilRecursion"),
    ("ignore_budget", "ignoreBudget"),
    ("triggers", "triggers"),
    ("match_persona_description", "matchPersonaDescription"),
    ("match_character_description", "matchCharacterDescription"),
    ("match_character_personality", "matchCharacterPersonality"),
    ("match_character_depth_prompt", "matchCharacterDepthPrompt"),
    ("match_scenario", "matchScenario"),
    ("match_creator_notes", "matchCreatorNotes"),
];

fn export_character_book(store: &Store, id: i64, name: &str) -> Result<Value> {
    let entries: Vec<Value> = store
        .entries(id)?
        .iter()
        .enumerate()
        .map(|(uid, entry)| {
            let lore = export_entry(entry, uid);
            let pick = |fields: &[(&str, &str)]| -> Map<String, Value> {
                fields
                    .iter()
                    .filter_map(|(book, field)| Some(((*book).into(), lore.get(field)?.clone())))
                    .collect()
            };
            let mut book = pick(&BOOK_FIELDS);
            book.insert("enabled".into(), json!(entry.enabled));
            book.insert("extensions".into(), Value::Object(pick(&BOOK_EXTENSIONS)));
            Value::Object(book)
        })
        .collect();
    Ok(json!({
        "name": name,
        "description": "",
        "scan_depth": null,
        "token_budget": 0,
        "recursive_scanning": false,
        "extensions": {},
        "entries": entries
    }))
}

// A valid transparent 1x1 PNG, used when a JSON-created record has no avatar.
const BLANK_PNG: &[u8] = &[
    137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0,
    0, 0, 31, 21, 196, 137, 0, 0, 0, 13, 73, 68, 65, 84, 8, 215, 99, 248, 207, 192, 240, 31, 0, 5,
    0, 1, 255, 114, 156, 82, 103, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
];

const PRESET_KEYS: [&str; 25] = [
    "openai.continue_nudge_prompt",
    "openai.continue_postfix",
    "openai.continue_prefill",
    "openai.custom_prompts",
    "openai.enhance_definitions_prompt",
    "openai.jailbreak_prompt",
    "openai.main_prompt",
    "openai.max_context",
    "openai.max_tokens",
    "openai.names_behavior",
    "openai.new_chat_prompt",
    "openai.new_example_chat_prompt",
    "openai.nsfw_prompt",
    "openai.personality_format",
    "openai.prompt_names",
    "openai.prompt_order",
    "openai.reasoning_effort",
    "openai.scenario_format",
    "openai.seed",
    "openai.squash_system_messages",
    "openai.stream",
    "openai.temp",
    "openai.top_p",
    "openai.verbosity",
    "openai.wi_format",
];

pub(crate) fn import_lorebook(store: &Store, name: &str, data: &Value) -> Result<i64> {
    validate_name(name)?;
    let object = data
        .get("entries")
        .and_then(Value::as_object)
        .ok_or_else(|| Error::Invalid("lorebook must contain an entries object".into()))?;
    if object.len() > MAX_ENTRIES {
        return Err(Error::Invalid("lorebook has too many entries".into()));
    }
    let mut entries = Vec::with_capacity(object.len());
    for value in object.values() {
        entries.push(import_entry(value)?);
    }
    store.import_lorebook(name, &entries)
}

pub(crate) fn export_lorebook(store: &Store, id: i64) -> Result<Value> {
    store
        .lorebooks()?
        .into_iter()
        .find(|book| book.id == id)
        .ok_or_else(|| Error::Invalid("no such lorebook".into()))?;
    let entries = store.entries(id)?;
    let mut output = Map::new();
    for (uid, entry) in entries.iter().enumerate() {
        output.insert(uid.to_string(), export_entry(entry, uid));
    }
    Ok(json!({ "entries": output }))
}

pub(crate) fn import_preset(store: &Store, name: &str, data: &Value) -> Result<Value> {
    validate_name(name)?;
    let input = data
        .as_object()
        .ok_or_else(|| Error::Invalid("preset must be a JSON object".into()))?;
    let mut preset = Map::new();
    for key in PRESET_KEYS {
        if let Some(value) = input.get(key) {
            preset.insert(key.into(), value.clone());
        }
    }
    import_portable_preset(input, &mut preset);
    sanitize(&mut preset);
    let mut settings = store
        .setting(SETTINGS)?
        .and_then(|value| value.as_object().cloned())
        .unwrap_or_default();
    let mut all = settings
        .get(PRESETS)
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    all.insert(name.into(), Value::Object(preset));
    settings.insert(PRESETS.into(), Value::Object(all));
    store.set_setting(SETTINGS, &Value::Object(settings))?;
    Ok(json!(name))
}

pub(crate) fn export_preset(store: &Store, name: &str) -> Result<Value> {
    validate_name(name)?;
    let settings = store.setting(SETTINGS)?.unwrap_or(Value::Null);
    let all = settings.get(PRESETS).unwrap_or(&Value::Null);
    let preset = all
        .get(name)
        .and_then(Value::as_object)
        .ok_or_else(|| Error::Invalid("no such preset".into()))?;
    let mut output = Map::new();
    export_mapped(
        preset,
        &mut output,
        "openai.max_context",
        "openai_max_context",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.max_tokens",
        "openai_max_tokens",
    );
    output.insert(
        "stream_openai".into(),
        preset.get("openai.stream").cloned().unwrap_or(json!(true)),
    );
    export_mapped(preset, &mut output, "openai.temp", "temperature");
    export_mapped(preset, &mut output, "openai.top_p", "top_p");
    export_mapped(preset, &mut output, "openai.seed", "seed");
    export_mapped(preset, &mut output, "openai.wi_format", "wi_format");
    export_mapped(
        preset,
        &mut output,
        "openai.scenario_format",
        "scenario_format",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.personality_format",
        "personality_format",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.new_chat_prompt",
        "new_chat_prompt",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.new_example_chat_prompt",
        "new_example_chat_prompt",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.continue_nudge_prompt",
        "continue_nudge_prompt",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.continue_prefill",
        "continue_prefill",
    );
    export_mapped(
        preset,
        &mut output,
        "openai.squash_system_messages",
        "squash_system_messages",
    );
    export_mapped(preset, &mut output, "openai.prompt_order", "prompt_order");
    output.insert("prompts".into(), export_prompts(preset));
    sanitize(&mut output);
    Ok(Value::Object(output))
}

fn import_entry(value: &Value) -> Result<LoreEntry> {
    let item = value
        .as_object()
        .ok_or_else(|| Error::Invalid("each lorebook entry must be an object".into()))?;
    let mut entry = LoreEntry {
        comment: string(item, "comment"),
        keys: strings(item, "key")?,
        secondary_keys: strings(item, "keysecondary")?,
        content: string(item, "content"),
        constant: boolean(item, "constant", false),
        enabled: !boolean(item, "disable", false),
        order: integer(item, "order", 100),
        position: match integer(item, "position", 0) {
            1 => Position::AfterChar,
            2 => Position::BeforeAuthorsNote,
            3 => Position::AfterAuthorsNote,
            4 => Position::AtDepth,
            5 => Position::BeforeExamples,
            6 => Position::AfterExamples,
            7 => Position::Outlet,
            _ => Position::BeforeChar,
        },
        depth: optional_unsigned(item, "depth")?.unwrap_or(4),
        role: role(item.get("role")),
        outlet_name: string(item, "outletName"),
        probability: u8::try_from(integer(item, "probability", 100).clamp(0, 100))
            .map_err(|error| Error::Invalid(error.to_string()))?,
        scan_depth: optional_unsigned(item, "scanDepth")?,
        case_sensitive: optional_bool(item, "caseSensitive"),
        match_whole_words: optional_bool(item, "matchWholeWords"),
        logic: match integer(item, "selectiveLogic", 0) {
            1 => Logic::NotAll,
            2 => Logic::NotAny,
            3 => Logic::AndAll,
            _ => Logic::AndAny,
        },
        ..Default::default()
    };
    entry.group.names = string(item, "group");
    entry.group.prioritize = boolean(item, "groupOverride", false);
    entry.group.weight = unsigned(item, "groupWeight", 100)?;
    entry.group.scoring = optional_bool(item, "useGroupScoring");
    entry.sticky = unsigned(item, "sticky", 0)?;
    entry.cooldown = unsigned(item, "cooldown", 0)?;
    entry.delay = unsigned(item, "delay", 0)?;
    entry.recursion.exclude = boolean(item, "excludeRecursion", false);
    entry.recursion.prevent = boolean(item, "preventRecursion", false);
    entry.recursion.delay_until = unsigned(item, "delayUntilRecursion", 0)?;
    entry.ignore_budget = boolean(item, "ignoreBudget", false);
    entry.triggers = strings(item, "triggers")?;
    entry.display_index = integer(item, "displayIndex", 0);
    entry.character_filter.names = nested_strings(item, "characterFilter", "names")?;
    entry.character_filter.tags = nested_strings(item, "characterFilter", "tags")?;
    entry.character_filter.is_exclude = item
        .get("characterFilter")
        .and_then(Value::as_object)
        .is_some_and(|filter| boolean(filter, "isExclude", false));
    for (key, source) in [
        ("matchPersonaDescription", Source::PersonaDescription),
        ("matchCharacterDescription", Source::CharacterDescription),
        ("matchCharacterPersonality", Source::CharacterPersonality),
        ("matchCharacterDepthPrompt", Source::CharacterDepthPrompt),
        ("matchScenario", Source::Scenario),
        ("matchCreatorNotes", Source::CreatorNotes),
    ] {
        if boolean(item, key, false) {
            entry.match_sources.push(source);
        }
    }
    Ok(entry)
}

fn export_entry(entry: &LoreEntry, uid: usize) -> Value {
    let position = match entry.position {
        Position::BeforeChar => 0,
        Position::AfterChar => 1,
        Position::BeforeAuthorsNote => 2,
        Position::AfterAuthorsNote => 3,
        Position::AtDepth => 4,
        Position::BeforeExamples => 5,
        Position::AfterExamples => 6,
        Position::Outlet => 7,
    };
    let logic = match entry.logic {
        Logic::AndAny => 0,
        Logic::NotAll => 1,
        Logic::NotAny => 2,
        Logic::AndAll => 3,
    };
    let role = match entry.role {
        Role::System => 0,
        Role::User => 1,
        Role::Assistant => 2,
    };
    let mut output = json!({
        "uid": uid, "key": entry.keys, "keysecondary": entry.secondary_keys,
        "comment": entry.comment, "content": entry.content, "constant": entry.constant,
        "selective": !entry.secondary_keys.is_empty(), "selectiveLogic": logic,
        "order": entry.order, "position": position, "disable": !entry.enabled,
        "displayIndex": entry.display_index, "group": entry.group.names,
        "groupOverride": entry.group.prioritize, "groupWeight": entry.group.weight,
        "useGroupScoring": entry.group.scoring, "sticky": entry.sticky,
        "cooldown": entry.cooldown, "delay": entry.delay, "probability": entry.probability,
        "useProbability": true, "depth": entry.depth, "role": role,
        "outletName": entry.outlet_name
    });
    let extra = json!({
        "excludeRecursion": entry.recursion.exclude,
        "preventRecursion": entry.recursion.prevent,
        "delayUntilRecursion": entry.recursion.delay_until, "scanDepth": entry.scan_depth,
        "caseSensitive": entry.case_sensitive, "matchWholeWords": entry.match_whole_words,
        "ignoreBudget": entry.ignore_budget, "triggers": entry.triggers,
        "matchPersonaDescription": entry.match_sources.contains(&Source::PersonaDescription),
        "matchCharacterDescription": entry.match_sources.contains(&Source::CharacterDescription),
        "matchCharacterPersonality": entry.match_sources.contains(&Source::CharacterPersonality),
        "matchCharacterDepthPrompt": entry.match_sources.contains(&Source::CharacterDepthPrompt),
        "matchScenario": entry.match_sources.contains(&Source::Scenario),
        "matchCreatorNotes": entry.match_sources.contains(&Source::CreatorNotes),
        "characterFilter": {
            "names": entry.character_filter.names, "tags": entry.character_filter.tags,
            "isExclude": entry.character_filter.is_exclude
        }
    });
    if let (Some(output), Some(extra)) = (output.as_object_mut(), extra.as_object()) {
        output.extend(extra.clone());
    }
    output
}

fn import_portable_preset(input: &Map<String, Value>, output: &mut Map<String, Value>) {
    for (source, target) in [
        ("openai_max_context", "openai.max_context"),
        ("openai_max_tokens", "openai.max_tokens"),
        ("temperature", "openai.temp"),
        ("top_p", "openai.top_p"),
        ("seed", "openai.seed"),
        ("wi_format", "openai.wi_format"),
        ("scenario_format", "openai.scenario_format"),
        ("personality_format", "openai.personality_format"),
        ("new_chat_prompt", "openai.new_chat_prompt"),
        ("new_example_chat_prompt", "openai.new_example_chat_prompt"),
        ("continue_nudge_prompt", "openai.continue_nudge_prompt"),
        ("continue_prefill", "openai.continue_prefill"),
        ("squash_system_messages", "openai.squash_system_messages"),
        ("stream_openai", "openai.stream"),
    ] {
        if let Some(value) = input.get(source) {
            output.insert(target.into(), value.clone());
        }
    }
    if let Some(order) = input
        .get("prompt_order")
        .and_then(Value::as_array)
        .and_then(|orders| orders.first())
        .and_then(|order| order.get("order"))
    {
        output.insert("openai.prompt_order".into(), order.clone());
    }
    if let Some(prompts) = input.get("prompts").and_then(Value::as_array) {
        let mut custom = Vec::new();
        let mut names = Map::new();
        for prompt in prompts {
            let Some(object) = prompt.as_object() else {
                continue;
            };
            let Some(identifier) = object.get("identifier").and_then(Value::as_str) else {
                continue;
            };
            let Some(content) = object.get("content") else {
                continue;
            };
            let target = match identifier {
                "main" => Some("openai.main_prompt"),
                "nsfw" => Some("openai.nsfw_prompt"),
                "jailbreak" => Some("openai.jailbreak_prompt"),
                "enhanceDefinitions" => Some("openai.enhance_definitions_prompt"),
                _ => None,
            };
            if let Some(target) = target {
                output.insert(target.into(), content.clone());
                if let Some(name) = object.get("name").filter(|n| n.is_string()) {
                    names.insert(identifier.into(), name.clone());
                }
            } else {
                let mut clean = Map::new();
                for key in ["identifier", "name", "role", "system_prompt", "content"] {
                    if let Some(value) = object.get(key) {
                        clean.insert(key.into(), value.clone());
                    }
                }
                custom.push(Value::Object(clean));
            }
        }
        if !custom.is_empty() {
            output.insert("openai.custom_prompts".into(), Value::Array(custom));
        }
        if !names.is_empty() {
            output.insert("openai.prompt_names".into(), Value::Object(names));
        }
    }
}

fn export_prompts(preset: &Map<String, Value>) -> Value {
    let mut prompts = Vec::new();
    for (identifier, name, key) in [
        ("main", "Main Prompt", "openai.main_prompt"),
        ("nsfw", "Auxiliary Prompt", "openai.nsfw_prompt"),
        (
            "jailbreak",
            "Post-History Instructions",
            "openai.jailbreak_prompt",
        ),
        (
            "enhanceDefinitions",
            "Enhance Definitions",
            "openai.enhance_definitions_prompt",
        ),
    ] {
        let name = preset
            .get("openai.prompt_names")
            .and_then(|names| names.get(identifier))
            .cloned()
            .unwrap_or_else(|| json!(name));
        if let Some(content) = preset.get(key) {
            prompts.push(json!({"identifier": identifier, "name": name, "role": "system", "system_prompt": true, "content": content}));
        }
    }
    if let Some(custom) = preset
        .get("openai.custom_prompts")
        .and_then(Value::as_array)
    {
        prompts.extend(custom.iter().cloned());
    }
    Value::Array(prompts)
}

fn sanitize(output: &mut Map<String, Value>) {
    const SENSITIVE: [&str; 15] = [
        "api_key",
        "apikey",
        "key",
        "password",
        "proxy_password",
        "reverse_proxy",
        "custom_url",
        "custom_include_body",
        "custom_exclude_body",
        "custom_include_headers",
        "vertexai_region",
        "vertexai_express_project_id",
        "azure_base_url",
        "azure_deployment_name",
        "workers_ai_account_id",
    ];
    output.retain(|key, _| !SENSITIVE.contains(&key.to_ascii_lowercase().as_str()));
    for value in output.values_mut() {
        match value {
            Value::Object(object) => sanitize(object),
            Value::Array(array) => {
                for item in array {
                    if let Value::Object(object) = item {
                        sanitize(object);
                    }
                }
            }
            _ => {}
        }
    }
}

fn export_mapped(
    input: &Map<String, Value>,
    output: &mut Map<String, Value>,
    source: &str,
    target: &str,
) {
    if let Some(value) = input.get(source) {
        output.insert(target.into(), value.clone());
    }
}

fn validate_name(name: &str) -> Result<()> {
    if name.trim().is_empty()
        || name.chars().count() > MAX_NAME
        || name.chars().any(char::is_control)
    {
        return Err(Error::Invalid(
            "name is empty, too long, or contains control characters".into(),
        ));
    }
    Ok(())
}

fn string(object: &Map<String, Value>, key: &str) -> String {
    object
        .get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned()
}
fn boolean(object: &Map<String, Value>, key: &str, default: bool) -> bool {
    object.get(key).and_then(Value::as_bool).unwrap_or(default)
}
fn integer(object: &Map<String, Value>, key: &str, default: i64) -> i64 {
    object.get(key).and_then(Value::as_i64).unwrap_or(default)
}
fn optional_bool(object: &Map<String, Value>, key: &str) -> Option<bool> {
    object.get(key).and_then(Value::as_bool)
}
fn unsigned(object: &Map<String, Value>, key: &str, default: u32) -> Result<u32> {
    match object.get(key) {
        None | Some(Value::Null) => Ok(default),
        Some(Value::Bool(value)) => Ok(u32::from(*value)),
        Some(value) => value
            .as_u64()
            .and_then(|number| u32::try_from(number).ok())
            .ok_or_else(|| {
                Error::Invalid(format!("entry {key} must be a non-negative 32-bit integer"))
            }),
    }
}
fn optional_unsigned(object: &Map<String, Value>, key: &str) -> Result<Option<usize>> {
    match object.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(value) => value
            .as_u64()
            .and_then(|number| usize::try_from(number).ok())
            .map(Some)
            .ok_or_else(|| Error::Invalid(format!("entry {key} must be a non-negative integer"))),
    }
}
fn strings(object: &Map<String, Value>, key: &str) -> Result<Vec<String>> {
    match object.get(key) {
        None | Some(Value::Null) => Ok(Vec::new()),
        Some(Value::Array(values)) => values
            .iter()
            .map(|value| {
                value
                    .as_str()
                    .map(str::to_owned)
                    .ok_or_else(|| Error::Invalid(format!("entry {key} must contain only strings")))
            })
            .collect(),
        Some(_) => Err(Error::Invalid(format!("entry {key} must be an array"))),
    }
}
fn nested_strings(object: &Map<String, Value>, parent: &str, key: &str) -> Result<Vec<String>> {
    object
        .get(parent)
        .and_then(Value::as_object)
        .map_or_else(|| Ok(Vec::new()), |nested| strings(nested, key))
}
fn role(value: Option<&Value>) -> Role {
    match value {
        Some(Value::Number(number)) if number.as_i64() == Some(1) => Role::User,
        Some(Value::Number(number)) if number.as_i64() == Some(2) => Role::Assistant,
        Some(Value::String(value)) if value == "user" => Role::User,
        Some(Value::String(value)) if value == "assistant" => Role::Assistant,
        _ => Role::System,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::KEY_BYTES;
    use rand::RngExt;

    fn store() -> (tempfile::TempDir, Store) {
        let directory = tempfile::tempdir().unwrap();
        let key: [u8; KEY_BYTES] = rand::rng().random();
        let store = Store::open(&directory.path().join("test.db"), &key).unwrap();
        (directory, store)
    }

    #[test]
    fn lorebook_round_trip_uses_portable_fields_and_new_ids() {
        let (_directory, store) = store();
        let data = json!({"entries": {"42": {
            "uid": 42, "key": ["moon"], "keysecondary": ["night"],
            "comment": "Moon lore", "content": "Silver", "position": 4,
            "role": 2, "probability": 75, "characterFilter": {
                "names": ["Ada"], "tags": ["hero"], "isExclude": true
            }
        }}});

        let id = import_lorebook(&store, "Sky", &data).unwrap();
        let saved = store.entries(id).unwrap();
        let entry = saved.first().unwrap();
        assert_ne!(entry.id, 42);
        assert_eq!(entry.keys, ["moon"]);
        assert_eq!(entry.position, Position::AtDepth);
        assert_eq!(entry.role, Role::Assistant);
        assert!(entry.character_filter.is_exclude);

        let exported = export_lorebook(&store, id).unwrap();
        assert!(exported.get("name").is_none());
        assert_eq!(exported.pointer("/entries/0/key/0"), Some(&json!("moon")));
        assert_eq!(exported.pointer("/entries/0/position"), Some(&json!(4)));
    }

    #[test]
    fn preset_import_and_export_drop_connection_data_and_keep_prompt_names() {
        let (_directory, store) = store();
        let main_name: String = (0..rand::rng().random_range(1..40))
            .map(|_| rand::rng().random_range('\u{20}'..='\u{2fff}'))
            .collect();
        let data = json!({
            "temperature": 0.7,
            "reverse_proxy": "https://user@example.test",
            "proxy_password": "secret",
            "prompts": [{
                "identifier": "custom", "name": "Safe", "content": "Text",
                "api_key": "also-secret"
            }, {
                "identifier": "main", "name": main_name, "content": "Be {{char}}."
            }]
        });

        import_preset(&store, "Portable", &data).unwrap();
        let stored = store.setting(SETTINGS).unwrap().unwrap();
        assert_eq!(
            stored.pointer("/openai.presets/Portable/openai.temp"),
            Some(&json!(0.7))
        );
        assert!(!stored.to_string().contains("secret"));

        let exported = export_preset(&store, "Portable").unwrap();
        assert_eq!(exported.get("temperature"), Some(&json!(0.7)));
        let main = exported
            .get("prompts")
            .and_then(Value::as_array)
            .and_then(|p| {
                p.iter()
                    .find(|p| p.get("identifier") == Some(&json!("main")))
            });
        assert_eq!(main.and_then(|p| p.get("name")), Some(&json!(main_name)));
        assert!(exported.get("reverse_proxy").is_none());
        assert!(!exported.to_string().contains("secret"));
    }

    #[test]
    fn malformed_lorebook_does_not_create_a_partial_book() {
        let (_directory, store) = store();
        let data = json!({"entries": {"0": {"key": ["valid"]}, "1": {"key": [7]}}});

        assert!(import_lorebook(&store, "Broken", &data).is_err());
        assert_eq!(store.lorebooks().unwrap().len(), 0);
    }

    #[test]
    fn character_json_and_png_round_trip_without_creator_identity() {
        let (_directory, store) = store();
        let (logic, sticky): (u8, u32) = (rand::rng().random_range(1..=3), rand::rng().random());
        let extensions =
            json!({"position": 1, "selectiveLogic": logic, "sticky": sticky, "group": "g"});
        let card = json!({
            "spec": "chara_card_v2",
            "data": {
                "name": "Ada", "description": "Explorer", "creator": "private-name",
                "character_book": {"entries": [{
                    "keys": ["map"], "secondary_keys": [], "content": "A hidden road",
                    "comment": "Road", "insertion_order": 50, "enabled": true,
                    "extensions": extensions
                }]}
            }
        });
        let source = serde_json::to_vec(&card).unwrap();
        let id = import_character(&store, document(&source).unwrap())
            .unwrap()
            .as_i64()
            .unwrap();
        let character = store.character(id).unwrap();
        assert_ne!(character.world, 0);
        let entries = store.entries(character.world).unwrap();
        let [entry] = entries.as_slice() else {
            panic!("{entries:?}")
        };
        assert_ne!(entry.logic, Logic::AndAny);
        assert_eq!(entry.sticky, sticky);

        let png = export_character(&store, &json!({"id": id, "format": "png"})).unwrap();
        assert!(png.starts_with(PNG_SIGNATURE));
        let (exported, avatar) = document(&png).unwrap();
        // What's kept as the avatar is the image alone, without the card's text.
        let pixels = |png: &[u8]| image::load_from_memory(png).unwrap().into_rgba8();
        assert_eq!(pixels(&avatar.unwrap().png), pixels(BLANK_PNG));
        assert_eq!(exported.pointer("/data/name"), Some(&json!("Ada")));
        assert_eq!(exported.pointer("/data/creator"), Some(&json!("")));
        assert_eq!(
            exported.pointer("/data/character_book/entries/0/keys/0"),
            Some(&json!("map"))
        );
        let sent = exported
            .pointer("/data/character_book/entries/0/extensions")
            .and_then(Value::as_object)
            .unwrap();
        for (key, value) in extensions.as_object().unwrap() {
            assert_eq!(sent.get(key), Some(value), "{key}");
        }
        assert!(!String::from_utf8_lossy(&png).contains("private-name"));
    }

    #[test]
    fn persona_export_removes_local_relationships_in_both_formats() {
        let (_directory, store) = store();
        let id = store
            .save_persona(&Persona {
                name: "Traveler".into(),
                description: "Sailor".into(),
                lorebook: 91,
                characters: vec![12, 13],
                ..Default::default()
            })
            .unwrap();
        for format in ["json", "png"] {
            let bytes = export_persona(&store, &json!({"id": id, "format": format})).unwrap();
            let (exported, _) = document(&bytes).unwrap();
            assert_eq!(exported.pointer("/data/name"), Some(&json!("Traveler")));
            assert_eq!(exported.pointer("/data/lorebook"), Some(&json!(0)));
            assert_eq!(exported.pointer("/data/characters"), Some(&json!([])));
        }
    }
}
