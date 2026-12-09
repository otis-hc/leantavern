//! World Info activation: entries whose keys appear in the
//! latest messages (or that are constant, sticky, or forced by a decorator) activate, recursively
//! when enabled, within the token budget, one per inclusion group; then they're sorted into the
//! prompt positions. Timed effects (sticky, cooldown) live with the chat.

use crate::api::Role;
use crate::model::{Logic, LoreEntry, Position, Source};
use crate::prompt::count_tokens;
use regex::{Regex, RegexBuilder};
use serde::{Deserialize, Serialize};
use std::cell::{OnceCell, RefCell};
use std::cmp::Reverse;
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::rc::Rc;

/// The cap on how many messages are scanned.
const MAX_SCAN_DEPTH: usize = 1000;
/// Where the Author's Note goes by default, and the entries around it.
const AUTHORS_NOTE_DEPTH: usize = 4;
/// A key regex may not compile to more than this (a hostile lorebook can't exhaust memory).
const REGEX_SIZE: usize = 1 << 20;

/// "Insertion Strategy": how global and character lore are ordered against each other.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Strategy {
    Evenly,
    CharacterFirst,
    GlobalFirst,
}

/// The global "World Info/Lorebook activation settings".
pub(crate) struct Settings {
    /// Messages scanned for keys.
    pub(crate) depth: usize,
    /// Share of the context lore may take, in percent.
    pub(crate) budget_percent: usize,
    /// Token cap on that share; 0: none.
    pub(crate) budget_cap: usize,
    /// Scan deeper until this many entries are active; 0: off.
    pub(crate) min_activations: usize,
    /// How deep that may go; 0: the whole chat.
    pub(crate) min_activations_depth_max: usize,
    /// 0: unlimited.
    pub(crate) max_recursion_steps: usize,
    pub(crate) strategy: Strategy,
    pub(crate) recursive: bool,
    pub(crate) overflow_alert: bool,
    pub(crate) matching: Matching,
}

/// Defaults for the entries that don't override them.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Matching {
    pub(crate) case_sensitive: bool,
    pub(crate) whole_words: bool,
    pub(crate) group_scoring: bool,
}

/// What one generation's scan sees.
pub(crate) struct Scan<'a> {
    pub(crate) settings: &'a Settings,
    /// Newest first, "Name: text" when names are included.
    pub(crate) messages: &'a [String],
    pub(crate) sources: &'a [(Source, &'a str)],
    /// Prompt text scanned along with the chat, at any depth.
    pub(crate) injects: &'a [String],
    /// "normal", "continue" or "swipe".
    pub(crate) trigger: &'a str,
    pub(crate) character: &'a str,
    pub(crate) tags: &'a [String],
    /// Messages in the chat, the clock of timed effects.
    pub(crate) chat_length: usize,
    pub(crate) max_context: usize,
}

/// The lore in play, by where it comes from.
pub(crate) struct Books<'a> {
    pub(crate) persona: &'a [LoreEntry],
    pub(crate) character: &'a [LoreEntry],
    pub(crate) global: &'a [LoreEntry],
}

/// Sticky and cooldown effects in progress, by entry id: kept with the chat between generations.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Timed {
    sticky: BTreeMap<i64, Effect>,
    cooldown: BTreeMap<i64, Effect>,
}

/// From chat length `start` until it reaches `end`. A protected one survives a regenerated reply.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
struct Effect {
    start: usize,
    end: usize,
    protected: bool,
}

/// The activated entries' text, by position.
#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct Activated {
    pub(crate) before: String,
    pub(crate) after: String,
    /// Example dialogue blocks to put before / after the card's.
    pub(crate) examples_before: Vec<String>,
    pub(crate) examples_after: Vec<String>,
    /// Insertions into the chat: depth, role, text.
    pub(crate) depth: Vec<(usize, Role, String)>,
    pub(crate) outlets: Vec<(String, String)>,
    /// The budget ran out and the user asked to hear about it.
    pub(crate) overflow_warning: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum State {
    Initial,
    Recursion,
    MinActivations,
}

enum Key {
    Plain(String),
    Pattern(Regex),
}

/// An entry ready to scan: macros filled, decorators taken off its content, keys compiled (plain
/// ones already lowercase when the entry ignores case).
struct Live<'a> {
    entry: &'a LoreEntry,
    content: String,
    force: Option<bool>,
    keys: Vec<Key>,
    secondary: Vec<Key>,
    case_sensitive: bool,
    whole_words: bool,
}

impl Live<'_> {
    fn found(&self, key: &Key, text: &Haystack) -> bool {
        match key {
            Key::Pattern(re) => re.is_match(&text.exact),
            Key::Plain(k) if self.case_sensitive => contains(&text.exact, k, self.whole_words),
            Key::Plain(k) => contains(text.lower(), k, self.whole_words),
        }
    }

    fn secondary_ok(&self, text: &Haystack) -> bool {
        let logic = self.entry.logic;
        let (mut any, mut all) = (false, true);
        for key in &self.secondary {
            let hit = self.found(key, text);
            any |= hit;
            all &= hit;
            if (logic == Logic::AndAny && hit) || (logic == Logic::NotAll && !hit) {
                return true;
            }
        }
        match logic {
            Logic::NotAny => !any,
            Logic::AndAll => all,
            Logic::AndAny | Logic::NotAll => false,
        }
    }

    /// Keys found, for "Use Group Scoring".
    fn score(&self, text: &Haystack) -> usize {
        if self.keys.is_empty() {
            return 0;
        }
        let hits = |keys: &[Key]| keys.iter().filter(|k| self.found(k, text)).count();
        let primary = hits(&self.keys);
        let secondary = hits(&self.secondary);
        match self.entry.logic {
            _ if self.secondary.is_empty() => primary,
            Logic::AndAny => primary.saturating_add(secondary),
            Logic::AndAll if secondary == self.secondary.len() => primary.saturating_add(secondary),
            _ => primary,
        }
    }

    fn groups(&self) -> impl Iterator<Item = &str> {
        self.entry
            .group
            .names
            .split(',')
            .map(str::trim)
            .filter(|g| !g.is_empty())
    }
}

/// What the scan reads: the messages to a depth, the extra sources an entry asks for, and the
/// recursion buffer.
struct Buffer<'a> {
    scan: &'a Scan<'a>,
    skew: usize,
    recurse: Vec<String>,
}

impl Buffer<'_> {
    const fn depth(&self) -> usize {
        self.scan.settings.depth.saturating_add(self.skew)
    }

    /// The messages to `depth`, the extra sources picked by bit in `sources`, and the recursion
    /// buffer (not while scanning deeper for Min Activations).
    fn build(&self, depth: usize, sources: u8, state: State) -> String {
        const JOINER: &str = "\n\x01";
        if depth == 0 {
            return String::new();
        }
        let mut text = String::from("\x01");
        for (index, message) in self.scan.messages.iter().take(depth).enumerate() {
            if index > 0 {
                text.push_str(JOINER);
            }
            text.push_str(message.trim());
        }
        for (bit, (_, value)) in self.scan.sources.iter().enumerate() {
            if sources & (1 << bit) != 0 {
                text.push_str(JOINER);
                text.push_str(value);
            }
        }
        for inject in self.scan.injects {
            text.push_str(JOINER);
            text.push_str(inject);
        }
        if state != State::MinActivations {
            for r in &self.recurse {
                text.push_str(JOINER);
                text.push_str(r);
            }
        }
        text
    }
}

/// A text keys are looked for in, lowercased once if an entry needs it.
struct Haystack {
    exact: String,
    lower: OnceCell<String>,
}

impl Haystack {
    fn lower(&self) -> &str {
        self.lower.get_or_init(|| self.exact.to_lowercase())
    }
}

/// One pass's scan texts: entries with the same depth and sources share one, built once.
struct Texts<'b> {
    buffer: &'b Buffer<'b>,
    state: State,
    built: RefCell<HashMap<(usize, u8), Rc<Haystack>>>,
}

impl<'b> Texts<'b> {
    fn new(buffer: &'b Buffer<'b>, state: State) -> Self {
        Self {
            buffer,
            state,
            built: RefCell::new(HashMap::new()),
        }
    }

    fn of(&self, live: &Live<'_>) -> Rc<Haystack> {
        let depth = live
            .entry
            .scan_depth
            .unwrap_or_else(|| self.buffer.depth())
            .min(MAX_SCAN_DEPTH);
        let sources = self
            .buffer
            .scan
            .sources
            .iter()
            .enumerate()
            .filter(|(_, (source, value))| {
                live.entry.match_sources.contains(source) && !value.is_empty()
            })
            .fold(0_u8, |bits, (bit, _)| bits | (1 << bit));
        let mut built = self.built.borrow_mut();
        Rc::clone(built.entry((depth, sources)).or_insert_with(|| {
            Rc::new(Haystack {
                exact: self.buffer.build(depth, sources, self.state),
                lower: OnceCell::new(),
            })
        }))
    }
}

/// Activates the lore for one generation, updating `timed`.
pub(crate) fn scan(
    scan: &Scan<'_>,
    books: &Books<'_>,
    timed: &mut Timed,
    fill: &impl Fn(&str) -> String,
) -> Activated {
    let set = scan.settings;
    let m = set.matching;
    let entries: Vec<Live<'_>> = ordered(books, set.strategy)
        .into_iter()
        .map(|e| live(e, fill, m))
        .collect();
    if entries.is_empty() {
        return Activated::default();
    }
    let effects = Effects::check(timed, &entries, scan.chat_length);
    let mut levels = recursion_levels(&entries);
    let mut level = levels.pop_front().unwrap_or(0);
    let mut buffer = Buffer {
        scan,
        skew: 0,
        recurse: Vec::new(),
    };
    let mut pass = Pass {
        budget: budget(set, scan.max_context),
        ..Pass::default()
    };
    let mut state = Some(State::Initial);
    let mut steps = 0usize;
    while let Some(now_state) = state {
        if set.max_recursion_steps > 0 && set.max_recursion_steps <= steps {
            break;
        }
        steps = steps.saturating_add(1);
        let texts = Texts::new(&buffer, now_state);
        let mut now: Vec<&Live<'_>> = entries
            .iter()
            .filter(|l| !pass.failed.contains(&l.entry.id) && !pass.ids.contains(&l.entry.id))
            .filter(|l| eligible(l, scan, &effects, now_state, level, set.recursive))
            .filter(|l| triggered(l, &texts, &effects))
            .collect();
        now.sort_by_key(|l| !effects.sticky.contains(&l.entry.id));
        include_one_per_group(&mut now, &pass.activated, &texts, &effects, m);
        drop(texts);
        pass.admit(&now, &effects);

        let recursing: Vec<&str> = now
            .iter()
            .filter(|l| !pass.failed.contains(&l.entry.id) && !l.entry.recursion.prevent)
            .map(|l| l.content.as_str())
            .collect();
        let recurse = set.recursive
            && !pass.overflowed
            && (!recursing.is_empty()
                || (now_state == State::MinActivations && !buffer.recurse.is_empty()));
        state = if recurse {
            Some(State::Recursion)
        } else if !pass.overflowed
            && pass.ids.len() < set.min_activations
            && !too_deep(set, buffer.depth(), scan.messages.len())
        {
            buffer.skew = buffer.skew.saturating_add(1);
            Some(State::MinActivations)
        } else if let Some(next) = levels.pop_front() {
            level = next;
            Some(State::Recursion)
        } else {
            None
        };
        if state.is_some() && !recursing.is_empty() {
            buffer.recurse.push(recursing.join("\n"));
        }
    }

    Effects::start(timed, &pass.activated, scan.chat_length);
    let mut out = place(pass.activated);
    out.overflow_warning = pass.overflowed && set.overflow_alert;
    out
}

/// Tokens the lore may take: a share of the context, capped.
fn budget(set: &Settings, max_context: usize) -> usize {
    let share = set
        .budget_percent
        .saturating_mul(max_context)
        .saturating_add(50)
        / 100;
    match set.budget_cap {
        0 => share.max(1),
        cap => share.max(1).min(cap),
    }
}

/// The "Delay until recursion" levels in use, lowest first.
fn recursion_levels(entries: &[Live<'_>]) -> VecDeque<u32> {
    let mut levels: Vec<u32> = entries
        .iter()
        .map(|l| l.entry.recursion.delay_until)
        .filter(|&d| d > 0)
        .collect();
    levels.sort_unstable();
    levels.dedup();
    VecDeque::from(levels)
}

/// Whether "Min Activations" may not scan any deeper.
const fn too_deep(set: &Settings, depth: usize, messages: usize) -> bool {
    (set.min_activations_depth_max > 0 && depth > set.min_activations_depth_max) || depth > messages
}

/// What the passes have activated so far, and the budget they share.
#[derive(Default)]
struct Pass<'a, 'b> {
    activated: Vec<&'b Live<'a>>,
    ids: HashSet<i64>,
    /// Entries that lost their probability roll: out for this generation.
    failed: HashSet<i64>,
    budget: usize,
    used: usize,
    overflowed: bool,
}

impl<'a, 'b> Pass<'a, 'b> {
    /// Rolls each triggered entry's probability and fits it in the budget; once it's full, only
    /// entries ignoring the budget get in.
    fn admit(&mut self, now: &[&'b Live<'a>], effects: &Effects) {
        let mut ignoring = now.iter().filter(|l| l.entry.ignore_budget).count();
        for l in now {
            let ignores_budget = l.entry.ignore_budget;
            if ignores_budget {
                ignoring = ignoring.saturating_sub(1);
            }
            if self.overflowed && !ignores_budget {
                if ignoring > 0 {
                    continue;
                }
                break;
            }
            if misses_probability(
                l.entry.probability,
                effects.sticky.contains(&l.entry.id),
                roll(),
            ) {
                self.failed.insert(l.entry.id);
                continue;
            }
            let cost = count_tokens(&l.content).saturating_add(1);
            if !ignores_budget && self.used.saturating_add(cost) > self.budget {
                self.overflowed = true;
                continue;
            }
            self.used = self.used.saturating_add(cost);
            self.ids.insert(l.entry.id);
            self.activated.push(l);
        }
    }
}

fn misses_probability(probability: u8, sticky: bool, random: f64) -> bool {
    probability < 100 && !sticky && random * 100.0 >= f64::from(probability)
}

/// Persona lore first, then character and global lore by the strategy; highest `order` first.
fn ordered<'a>(books: &Books<'a>, strategy: Strategy) -> Vec<&'a LoreEntry> {
    let sorted = |lists: &[&'a [LoreEntry]]| {
        let mut v: Vec<&'a LoreEntry> = lists.iter().flat_map(|l| l.iter()).collect();
        v.sort_by_key(|e| Reverse(e.order));
        v
    };
    let mut out = sorted(&[books.persona]);
    match strategy {
        Strategy::Evenly => out.extend(sorted(&[books.global, books.character])),
        Strategy::CharacterFirst => {
            out.extend(sorted(&[books.character]));
            out.extend(sorted(&[books.global]));
        }
        Strategy::GlobalFirst => {
            out.extend(sorted(&[books.global]));
            out.extend(sorted(&[books.character]));
        }
    }
    out
}

fn live<'a>(entry: &'a LoreEntry, fill: &impl Fn(&str) -> String, m: Matching) -> Live<'a> {
    let (force, content) = decorators(&entry.content);
    let case_sensitive = entry.case_sensitive.unwrap_or(m.case_sensitive);
    let keys = |list: &[String]| -> Vec<Key> {
        list.iter()
            .filter_map(|raw| {
                let k = fill(raw);
                let k = k.trim();
                if k.is_empty() {
                    None
                } else {
                    Some(pattern(k).map_or_else(
                        || {
                            Key::Plain(if case_sensitive {
                                k.to_owned()
                            } else {
                                k.to_lowercase()
                            })
                        },
                        Key::Pattern,
                    ))
                }
            })
            .collect()
    };
    Live {
        entry,
        content: fill(content),
        force,
        keys: keys(&entry.keys),
        secondary: keys(&entry.secondary_keys),
        case_sensitive,
        whole_words: entry.match_whole_words.unwrap_or(m.whole_words),
    }
}

/// Leading `@@activate` / `@@dont_activate` lines: `Some(true)` / `Some(false)`, and the rest.
fn decorators(content: &str) -> (Option<bool>, &str) {
    let mut force = None;
    let mut rest = content;
    while let Some(line) = rest.strip_prefix("@@") {
        let (head, tail) = line.split_once('\n').unwrap_or((line, ""));
        let head = head.strip_prefix('@').unwrap_or(head);
        if head.starts_with("activate") {
            force = Some(true);
        } else if head.starts_with("dont_activate") {
            force = Some(false);
        }
        rest = tail;
    }
    (force, rest)
}

/// A `/pattern/flags` key; `None` for plain text.
fn pattern(key: &str) -> Option<Regex> {
    let body = key.strip_prefix('/')?;
    let (pattern, flags) = body.rsplit_once('/')?;
    if pattern.is_empty() || !flags.chars().all(|f| "gimsuy".contains(f)) {
        return None;
    }
    let mut escaped = false;
    for c in pattern.chars() {
        if c == '/' && !escaped {
            return None;
        }
        escaped = c == '\\' && !escaped;
    }
    RegexBuilder::new(&pattern.replace("\\/", "/"))
        .case_insensitive(flags.contains('i'))
        .multi_line(flags.contains('m'))
        .dot_matches_new_line(flags.contains('s'))
        .size_limit(REGEX_SIZE)
        .build()
        .ok()
}

/// Plain matching: anywhere, or with whole words as a single word between non-word characters
/// (a key of several words still matches anywhere).
fn contains(text: &str, key: &str, whole_words: bool) -> bool {
    if !whole_words || key.split_whitespace().nth(1).is_some() {
        return text.contains(key);
    }
    let word = |c: Option<char>| c.is_some_and(|c| c.is_ascii_alphanumeric() || c == '_');
    text.match_indices(key).any(|(at, _)| {
        let (head, tail) = text.split_at(at);
        !word(head.chars().next_back())
            && !word(tail.get(key.len()..).and_then(|t| t.chars().next()))
    })
}

/// Everything short of the keys: switched on, for this generation type and character, not held
/// back by a timed effect or recursion setting.
fn eligible(
    l: &Live<'_>,
    scan: &Scan<'_>,
    effects: &Effects,
    state: State,
    level: u32,
    recursive: bool,
) -> bool {
    let e = l.entry;
    if !e.enabled || (!e.triggers.is_empty() && !e.triggers.iter().any(|t| t == scan.trigger)) {
        return false;
    }
    let f = &e.character_filter;
    let kept = |hit: bool| hit != f.is_exclude;
    if !f.names.is_empty() && !kept(f.names.iter().any(|n| n == scan.character)) {
        return false;
    }
    if !f.tags.is_empty() && !kept(f.tags.iter().any(|t| scan.tags.contains(t))) {
        return false;
    }
    let sticky = effects.sticky.contains(&e.id);
    if effects.delay.contains(&e.id) || (effects.cooldown.contains(&e.id) && !sticky) {
        return false;
    }
    let delayed = e.recursion.delay_until;
    let held = if state == State::Recursion {
        delayed > level || (recursive && e.recursion.exclude)
    } else {
        delayed > 0
    };
    sticky || !held
}

fn triggered(l: &Live<'_>, texts: &Texts<'_>, effects: &Effects) -> bool {
    if let Some(force) = l.force {
        return force;
    }
    if l.entry.constant || effects.sticky.contains(&l.entry.id) {
        return true;
    }
    if l.keys.is_empty() {
        return false;
    }
    let text = texts.of(l);
    l.keys.iter().any(|k| l.found(k, &text)) && (l.secondary.is_empty() || l.secondary_ok(&text))
}

/// Inclusion groups: per group, sticky entries win; else (with scoring) the best-matching ones
/// compete; a group already active stays as it is; else a prioritized entry or a weighted roll.
fn include_one_per_group(
    now: &mut Vec<&Live<'_>>,
    activated: &[&Live<'_>],
    texts: &Texts<'_>,
    effects: &Effects,
    m: Matching,
) {
    let mut groups: Vec<(&str, Vec<usize>)> = Vec::new();
    for (i, l) in now.iter().enumerate() {
        for g in l.groups() {
            match groups.iter_mut().find(|(name, _)| *name == g) {
                Some((_, members)) => members.push(i),
                None => groups.push((g, vec![i])),
            }
        }
    }
    if groups.is_empty() {
        return;
    }
    let entry = |i: &usize| now.get(*i).copied();
    let mut removed: HashSet<usize> = HashSet::new();
    for (name, members) in &mut groups {
        let sticky: Vec<usize> = members
            .iter()
            .copied()
            .filter(|i| entry(i).is_some_and(|l| effects.sticky.contains(&l.entry.id)))
            .collect();
        if !sticky.is_empty() {
            removed.extend(members.iter().filter(|i| !sticky.contains(i)));
            continue;
        }
        let competes = |l: &Live<'_>| l.entry.group.scoring.unwrap_or(m.group_scoring);
        if members.iter().any(|i| entry(i).is_some_and(competes)) {
            let scores: Vec<usize> = members
                .iter()
                .map(|i| entry(i).map_or(0, |l| l.score(&texts.of(l))))
                .collect();
            let best = scores.iter().copied().max().unwrap_or(0);
            let mut kept = Vec::new();
            for (i, score) in members.iter().zip(scores) {
                if score < best && entry(i).is_some_and(competes) {
                    removed.insert(*i);
                } else {
                    kept.push(*i);
                }
            }
            *members = kept;
        }
        if activated.iter().any(|l| l.groups().any(|g| g == *name)) {
            removed.extend(members.iter());
            continue;
        }
        if members.len() <= 1 {
            continue;
        }
        let winner = members
            .iter()
            .copied()
            .filter(|i| entry(i).is_some_and(|l| l.entry.group.prioritize))
            .max_by_key(|i| entry(i).map(|l| (l.entry.order, Reverse(*i))))
            .or_else(|| weighted(members, |i| entry(i).map_or(0, |l| l.entry.group.weight)));
        removed.extend(members.iter().filter(|i| Some(**i) != winner));
    }
    let mut i = 0usize;
    now.retain(|_| {
        let keep = !removed.contains(&i);
        i = i.saturating_add(1);
        keep
    });
}

fn weighted(members: &[usize], weight: impl Fn(&usize) -> u32) -> Option<usize> {
    let total: f64 = members.iter().map(|i| f64::from(weight(i))).sum();
    let target = roll() * total;
    let mut sum = 0.0;
    for i in members {
        sum += f64::from(weight(i));
        if target <= sum {
            return Some(*i);
        }
    }
    members.last().copied()
}

/// A number in `[0, 1)`, like `Math.random()`; 0 if the OS generator fails, which it only does
/// when the system is already broken.
fn roll() -> f64 {
    let mut bits = [0_u8; 4];
    if crate::random(&mut bits).is_err() {
        return 0.0;
    }
    f64::from(u32::from_ne_bytes(bits)) / 4_294_967_296.0
}

/// The timed effects for this generation, after expiring the ended ones.
struct Effects {
    sticky: HashSet<i64>,
    cooldown: HashSet<i64>,
    delay: HashSet<i64>,
}

impl Effect {
    fn new(start: usize, length: u32, protected: bool) -> Self {
        Self {
            start,
            end: start.saturating_add(usize::try_from(length).unwrap_or(usize::MAX)),
            protected,
        }
    }
}

impl Effects {
    /// Starts the sticky and cooldown effects of entries just activated.
    fn start(timed: &mut Timed, activated: &[&Live<'_>], length: usize) {
        for l in activated {
            let e = l.entry;
            if e.sticky > 0 {
                timed
                    .sticky
                    .entry(e.id)
                    .or_insert_with(|| Effect::new(length, e.sticky, false));
            }
            if e.cooldown > 0 {
                timed
                    .cooldown
                    .entry(e.id)
                    .or_insert_with(|| Effect::new(length, e.cooldown, false));
            }
        }
    }

    fn check(timed: &mut Timed, entries: &[Live<'_>], length: usize) -> Self {
        let by_id: HashMap<i64, &LoreEntry> =
            entries.iter().map(|l| (l.entry.id, l.entry)).collect();
        // Removes the ended effects of one kind; returns the active ones and the entries whose
        // effect just ended.
        let expire = |map: &mut BTreeMap<i64, Effect>, configured: fn(&LoreEntry) -> u32| {
            let mut active = HashSet::new();
            let mut ended = Vec::new();
            map.retain(|id, effect| {
                if length <= effect.start && !effect.protected {
                    return false;
                }
                let Some(entry) = by_id.get(id) else {
                    return length < effect.end;
                };
                if configured(entry) == 0 {
                    return false;
                }
                if length >= effect.end {
                    ended.push(*entry);
                    return false;
                }
                active.insert(*id);
                true
            });
            (active, ended)
        };
        let (sticky, ended) = expire(&mut timed.sticky, |e| e.sticky);
        for e in ended.into_iter().filter(|e| e.cooldown > 0) {
            timed
                .cooldown
                .insert(e.id, Effect::new(length, e.cooldown, true));
        }
        let (cooldown, _) = expire(&mut timed.cooldown, |e| e.cooldown);
        let delay = entries
            .iter()
            .filter(|l| usize::try_from(l.entry.delay).is_ok_and(|d| length < d))
            .map(|l| l.entry.id)
            .collect();
        Self {
            sticky,
            cooldown,
            delay,
        }
    }
}

/// Sorts the activated entries into their positions, lowest `order` first.
fn place(mut activated: Vec<&Live<'_>>) -> Activated {
    activated.sort_by_key(|l| Reverse(l.entry.order));
    let mut out = Activated::default();
    let (mut before, mut after, mut note_before, mut note_after) =
        (Vec::new(), Vec::new(), Vec::new(), Vec::new());
    let mut depth: Vec<(usize, Role, Vec<&str>)> = Vec::new();
    for l in &activated {
        let e = l.entry;
        let text = l.content.as_str();
        if text.is_empty() {
            continue;
        }
        match e.position {
            Position::BeforeChar => before.push(text),
            Position::AfterChar => after.push(text),
            Position::BeforeExamples => out.examples_before.push(text.to_owned()),
            Position::AfterExamples => out.examples_after.push(text.to_owned()),
            Position::BeforeAuthorsNote => note_before.push(text),
            Position::AfterAuthorsNote => note_after.push(text),
            Position::AtDepth => match depth
                .iter_mut()
                .find(|(d, r, _)| *d == e.depth && *r == e.role)
            {
                Some((_, _, texts)) => texts.push(text),
                None => depth.push((e.depth, e.role, vec![text])),
            },
            Position::Outlet if e.outlet_name.is_empty() => {}
            Position::Outlet => match out.outlets.iter_mut().find(|(n, _)| *n == e.outlet_name) {
                Some((_, joined)) => {
                    joined.push('\n');
                    joined.push_str(text);
                }
                None => out.outlets.push((e.outlet_name.clone(), text.to_owned())),
            },
        }
    }
    // Collected highest order first; the prompt reads lowest first.
    let ascending = |mut v: Vec<&str>| {
        v.reverse();
        v.join("\n")
    };
    out.before = ascending(before);
    out.after = ascending(after);
    out.examples_after.reverse();
    let note = [ascending(note_before), ascending(note_after)]
        .into_iter()
        .filter(|t| !t.is_empty())
        .collect::<Vec<_>>()
        .join("\n");
    out.depth = depth
        .into_iter()
        .map(|(d, r, texts)| (d, r, ascending(texts)))
        .collect();
    if !note.is_empty() {
        out.depth.push((AUTHORS_NOTE_DEPTH, Role::System, note));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Group;
    use rand::RngExt;

    fn word(rng: &mut impl rand::Rng) -> String {
        (0..rng.random_range(4..10))
            .map(|_| rng.random_range('a'..='z'))
            .collect()
    }

    fn settings(recursive: bool) -> Settings {
        Settings {
            depth: 2,
            budget_percent: 100,
            budget_cap: 0,
            min_activations: 0,
            min_activations_depth_max: 0,
            max_recursion_steps: 0,
            strategy: Strategy::CharacterFirst,
            recursive,
            overflow_alert: false,
            matching: Matching {
                case_sensitive: false,
                whole_words: true,
                group_scoring: false,
            },
        }
    }

    fn entry(id: i64, keys: &[&str], content: &str) -> LoreEntry {
        LoreEntry {
            id,
            keys: keys.iter().map(|k| (*k).to_owned()).collect(),
            content: content.to_owned(),
            ..Default::default()
        }
    }

    #[test]
    fn probability_and_budget_boundaries_are_inclusive() {
        assert!(misses_probability(0, false, 0.0));
        assert!(!misses_probability(100, false, 0.999));
        assert!(!misses_probability(0, true, 0.999));

        let content = "fits exactly";
        let mut exact = entry(1, &[], content);
        exact.constant = true;
        let mut settings = settings(false);
        settings.budget_cap = count_tokens(content).saturating_add(1);
        let input = Scan {
            settings: &settings,
            messages: &[],
            sources: &[],
            injects: &[],
            trigger: "normal",
            character: "",
            tags: &[],
            chat_length: 0,
            max_context: usize::MAX,
        };
        let books = Books {
            persona: &[],
            character: &[exact],
            global: &[],
        };

        let activated = scan(&input, &books, &mut Timed::default(), &str::to_owned);
        assert_eq!(activated.before, content);
    }

    #[test]
    fn keys_logic_recursion_and_groups() {
        let mut rng = rand::rng();
        let (a, b, c, d) = (
            word(&mut rng),
            word(&mut rng),
            word(&mut rng),
            word(&mut rng),
        );
        let lore = [
            // Found by a case-insensitive regex; its content leads on to `b`.
            entry(
                1,
                &[&format!("/{}/i", a.to_uppercase())],
                &format!("#1 {b}"),
            ),
            // Only by recursion.
            entry(2, &[&b], "#2"),
            // The optional filter blocks it: NOT ANY of `a`.
            LoreEntry {
                secondary_keys: vec![a.clone()],
                logic: Logic::NotAny,
                ..entry(3, &[&a], "#3")
            },
            // Part of a word only: whole words keep it out.
            entry(4, &[a.get(..3).unwrap()], "#4"),
            // Of two in a group, the prioritized one wins.
            LoreEntry {
                group: Group {
                    names: c.clone(),
                    prioritize: true,
                    ..Group::default()
                },
                position: Position::AtDepth,
                depth: 1,
                role: Role::User,
                ..entry(5, &[&a], "#5")
            },
            LoreEntry {
                group: Group {
                    names: c,
                    ..Group::default()
                },
                ..entry(6, &[&a], "#6")
            },
            LoreEntry {
                constant: true,
                position: Position::Outlet,
                outlet_name: d.clone(),
                ..entry(7, &[], "#7")
            },
        ];
        let messages = [format!("{a}!"), String::from("older")];
        let set = settings(true);
        let scan_with = |set: &Settings, timed: &mut Timed| {
            scan(
                &Scan {
                    settings: set,
                    messages: &messages,
                    sources: &[],
                    injects: &[],
                    trigger: "normal",
                    character: "",
                    tags: &[],
                    chat_length: 2,
                    max_context: 1000,
                },
                &Books {
                    persona: &[],
                    character: &lore,
                    global: &[],
                },
                timed,
                &|t: &str| t.to_owned(),
            )
        };
        let out = scan_with(&set, &mut Timed::default());
        assert_eq!(out.before, format!("#2\n#1 {b}"));
        assert_eq!(out.depth, vec![(1, Role::User, "#5".to_owned())]);
        assert_eq!(out.outlets, vec![(d, "#7".to_owned())]);

        let out = scan_with(&settings(false), &mut Timed::default());
        assert_eq!(out.before, format!("#1 {b}"));
    }

    #[test]
    fn sticky_outlasts_its_keys_then_cools_down() {
        let lore = [LoreEntry {
            sticky: 2,
            cooldown: 1,
            ..entry(1, &["dragon"], "lair")
        }];
        let set = settings(false);
        let mut timed = Timed::default();
        let mut active_at = |length: usize, text: &str| {
            let messages = [text.to_owned()];
            let out = scan(
                &Scan {
                    settings: &set,
                    messages: &messages,
                    sources: &[],
                    injects: &[],
                    trigger: "normal",
                    character: "",
                    tags: &[],
                    chat_length: length,
                    max_context: 1000,
                },
                &Books {
                    persona: &[],
                    character: &[],
                    global: &lore,
                },
                &mut timed,
                &|t: &str| t.to_owned(),
            );
            !out.before.is_empty()
        };
        assert!(active_at(1, "a dragon"));
        assert!(active_at(2, "quiet"));
        assert!(!active_at(3, "a dragon"));
        assert!(active_at(4, "a dragon"));
    }
}
