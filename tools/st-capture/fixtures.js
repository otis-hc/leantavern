// The sample chat and character list from tools/preview, filled into SillyTavern's own templates
// (its scripts are stripped, so nothing else renders them).
const MESSAGES = [
    { name: 'Marlo', avatar: '/characters/marlo.png', time: '9:12am',
      text: '<em>The door of the Lantern Inn swings shut behind you, and the rain stays outside.</em> '
          + '<q>"You look soaked through, friend. Sit by the fire."</q> <em>Marlo slides a bowl of stew across '
          + 'the counter and nods at the empty stool.</em>' },
    { name: 'User', avatar: '/img/user-default.png', time: '9:13am', user: true,
      text: '<q>"Thanks. Is there a room for the night?"</q> <em>I shake the rain off my coat.</em>' },
    { name: 'Marlo', avatar: '/characters/marlo.png', time: '9:13am', swipes: '2/3',
      text: '<q>"Last one upstairs, with a window over the river."</q> <em>He sets a brass key beside your '
          + 'bowl.</em> <q>"Eat first. The stairs creak, but the bed doesn\'t."</q>' },
];
const CHARACTERS = [
    { name: 'Marlo', avatar: '/characters/marlo.png', version: '1.0',
      description: 'Marlo keeps the Lantern Inn at the crossroads, where travelers trade stories for a hot meal.' },
    { name: 'Assistant', avatar: '/img/ai4.png', description: 'A helpful assistant.' },
];

const template = id => document.querySelector(`#${id} > *`).cloneNode(true);

const chat = document.getElementById('chat');
MESSAGES.forEach((m, i) => {
    const mes = template('message_template');
    mes.setAttribute('mesid', i);
    mes.setAttribute('ch_name', m.name);
    mes.setAttribute('is_user', !!m.user);
    mes.setAttribute('is_system', false);
    mes.querySelector('.avatar img').src = m.avatar;
    mes.querySelector('.name_text').textContent = m.name;
    mes.querySelector('.timestamp').textContent = `October 3, 2026 ${m.time}`;
    mes.querySelector('.mes_text').innerHTML = `<p>${m.text}</p>`;
    if (m.swipes) {
        mes.classList.add('last_mes', 'swipes_visible');
        mes.querySelector('.swipes-counter').textContent = m.swipes;
    }
    chat.append(mes);
});

const list = document.getElementById('rm_print_characters_block');
CHARACTERS.forEach(ch => {
    const block = template('character_template');
    block.querySelector('.avatar img').src = ch.avatar;
    block.querySelector('.ch_name').textContent = ch.name;
    block.querySelector('.character_version').textContent = ch.version ?? '';
    block.querySelector('.ch_description').textContent = ch.description;
    block.querySelectorAll('.ch_add_placeholder, .ch_assistant, .ch_avatar_url, .ch_fav_icon')
        .forEach(el => el.remove());
    list.before(block);
});
