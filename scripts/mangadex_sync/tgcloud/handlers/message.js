import { api, db } from 'sdk';
import { eq } from 'sdk/db';
import { settings, tags, manga, covers, chapters, pages } from '../schema.js';

async function getSetting(key) {
  const row = await db.select().from(settings).where(eq(settings.key, key)).get();
  return row ? row.value : null;
}

async function setSetting(key, value) {
  await db
    .insert(settings)
    .values({ key, value: String(value) })
    .onConflictDoUpdate({
      target: settings.key,
      set: { value: String(value) },
    })
    .run();
}

export default async function (message) {
  const chatId = message?.chat?.id;
  const userId = message?.from?.id;
  const text = (message?.text || '').trim();
  if (!chatId || !text) return;

  const [cmd, ...rest] = text.split(/\s+/);
  const arg = rest.join(' ').trim();

  if (cmd === '/setchannel') {
    const owner = await getSetting('admin_user_id');
    if (owner && String(userId) !== String(owner)) {
      await api.sendMessage({ chat_id: chatId, text: 'Unauthorized: owner already configured.' });
      return;
    }
    if (!arg || !/^-?\d+$/.test(arg)) {
      await api.sendMessage({ chat_id: chatId, text: 'Usage: /setchannel -1001234567890' });
      return;
    }
    if (!owner && userId) {
      await setSetting('admin_user_id', userId);
    }
    await setSetting('storage_channel_id', arg);
    await api.sendMessage({
      chat_id: chatId,
      text: `Storage channel set to ${arg}. Make sure this bot is an Admin of that channel.`,
    });
    return;
  }

  if (cmd === '/stats') {
    const [mCnt, chCnt, cvCnt, pgCnt, tCnt] = await Promise.all([
      db.$count(manga),
      db.$count(chapters),
      db.$count(covers),
      db.$count(pages),
      db.$count(tags),
    ]);
    await api.sendMessage({
      chat_id: chatId,
      text: `MangaDex Serverless DB\n• Manga: ${mCnt}\n• Chapters: ${chCnt}\n• Covers: ${cvCnt}\n• Pages: ${pgCnt}\n• Tags: ${tCnt}`,
    });
    return;
  }

  if (cmd === '/manga' && arg) {
    const row = await db.select().from(manga).where(eq(manga.id, arg)).get();
    if (!row) {
      await api.sendMessage({ chat_id: chatId, text: `Manga not found: ${arg}` });
      return;
    }
    const cov = await db.select().from(covers).where(eq(covers.mangaId, row.id)).get();
    const caption = `${row.title}\nMD: ${row.id}\nMAL: ${row.malId ?? 'none'}\nStatus: ${row.status ?? '?'} | Year: ${row.year ?? '?'}`;
    if (cov?.tgFileId) {
      await api.sendDocument({ chat_id: chatId, document: cov.tgFileId, caption });
    } else {
      await api.sendMessage({ chat_id: chatId, text: caption });
    }
    return;
  }

  if (cmd === '/mal' && arg && /^\d+$/.test(arg)) {
    const rows = await db.select().from(manga).where(eq(manga.malId, Number(arg))).all();
    if (!rows.length) {
      await api.sendMessage({ chat_id: chatId, text: `No manga mapped to MAL ID ${arg}` });
      return;
    }
    const lines = rows.map((r) => `• ${r.title} (${r.id})`);
    await api.sendMessage({ chat_id: chatId, text: `MAL #${arg}:\n${lines.join('\n')}` });
    return;
  }

  if (cmd === '/page' && arg) {
    const pg = await db.select().from(pages).where(eq(pages.mdPageId, arg)).get();
    if (!pg) {
      await api.sendMessage({ chat_id: chatId, text: `Page not found: ${arg}` });
      return;
    }
    const caption = `md_page_id: ${pg.mdPageId}\ntg_file_unique_id: ${pg.tgFileUniqueId}\nmsg_id: ${pg.tgMsgId}\nmal_id: ${pg.malId ?? 'none'}`;
    if (pg.tgFileId) {
      await api.sendDocument({ chat_id: chatId, document: pg.tgFileId, caption });
    } else {
      await api.sendMessage({ chat_id: chatId, text: caption });
    }
    return;
  }

  if (cmd === '/file' && arg) {
    const pg = await db.select().from(pages).where(eq(pages.tgFileUniqueId, arg)).get();
    if (pg) {
      const caption = `md_page_id: ${pg.mdPageId}\ntg_file_unique_id: ${pg.tgFileUniqueId}\nmanga_id: ${pg.mangaId}\nmal_id: ${pg.malId ?? 'none'}`;
      await api.sendDocument({ chat_id: chatId, document: pg.tgFileId, caption });
      return;
    }
    const cv = await db.select().from(covers).where(eq(covers.tgFileUniqueId, arg)).get();
    if (cv) {
      const caption = `cover_id: ${cv.id}\ntg_file_unique_id: ${cv.tgFileUniqueId}\nmanga_id: ${cv.mangaId}\nmal_id: ${cv.malId ?? 'none'}`;
      await api.sendDocument({ chat_id: chatId, document: cv.tgFileId, caption });
      return;
    }
    await api.sendMessage({ chat_id: chatId, text: `No file mapped to unique_id: ${arg}` });
    return;
  }

  await api.sendMessage({
    chat_id: chatId,
    text: 'Commands:\n/setchannel -100...\n/stats\n/manga <uuid>\n/mal <mal_id>\n/page <md_page_id>\n/file <tg_file_unique_id>',
  });
}
