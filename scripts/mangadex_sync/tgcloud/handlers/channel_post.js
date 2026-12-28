import { api, db } from 'sdk';
import { eq, sql } from 'sdk/db';
import { settings, tags, manga, covers, chapters, pages } from '../schema.js';

const CHUNK_SIZE = 20;

function parseHeader(caption) {
  if (!caption) return null;
  const firstLine = caption.split('\n', 1)[0].trim();
  if (!firstLine.startsWith('{')) return null;
  try {
    return JSON.parse(firstLine);
  } catch {
    return null;
  }
}

function decodeContent(raw) {
  if (typeof raw === 'string') return raw;
  return new TextDecoder('utf-8').decode(raw);
}

async function getSetting(key) {
  const row = await db.select().from(settings).where(eq(settings.key, key)).get();
  return row ? row.value : null;
}

async function upsertInChunks(tableRef, rows, target, buildSet) {
  for (let i = 0; i < rows.length; i += CHUNK_SIZE) {
    const chunk = rows.slice(i, i + CHUNK_SIZE);
    await db
      .insert(tableRef)
      .values(chunk)
      .onConflictDoUpdate({
        target,
        set: buildSet(),
      })
      .run();
  }
}

async function ingestBatch(fileId) {
  const raw = await api.getFileContent({ file_id: fileId });
  const payload = JSON.parse(decodeContent(raw));
  const items = Array.isArray(payload.items) ? payload.items : [];
  if (!items.length) return;

  if (payload.kind === 'tags') {
    const rows = items.map((t) => ({
      id: String(t.id),
      name: String(t.name || t.id),
      groupName: String(t.group_name || ''),
      rawJson: JSON.stringify(t.raw_json ?? t),
    }));
    await upsertInChunks(tags, rows, tags.id, () => ({
      name: sql`excluded.name`,
      groupName: sql`excluded.group_name`,
      rawJson: sql`excluded.raw_json`,
    }));
  } else if (payload.kind === 'manga') {
    const rows = items.map((m) => ({
      id: String(m.id),
      title: String(m.title || m.id),
      malId: m.mal_id != null ? Number(m.mal_id) : null,
      malSource: m.mal_source ? String(m.mal_source) : null,
      anilistId: m.anilist_id ? String(m.anilist_id) : null,
      status: m.status ? String(m.status) : null,
      year: m.year != null ? Number(m.year) : null,
      contentRating: m.content_rating ? String(m.content_rating) : null,
      originalLanguage: m.original_language ? String(m.original_language) : null,
      createdAt: m.created_at ? String(m.created_at) : null,
      updatedAt: m.updated_at ? String(m.updated_at) : null,
      statsJson: m.stats != null ? JSON.stringify(m.stats) : null,
      rawJson: JSON.stringify(m.raw_json ?? m),
    }));
    await upsertInChunks(manga, rows, manga.id, () => ({
      title: sql`excluded.title`,
      malId: sql`excluded.mal_id`,
      malSource: sql`excluded.mal_source`,
      anilistId: sql`excluded.anilist_id`,
      status: sql`excluded.status`,
      year: sql`excluded.year`,
      contentRating: sql`excluded.content_rating`,
      originalLanguage: sql`excluded.original_language`,
      updatedAt: sql`excluded.updated_at`,
      statsJson: sql`excluded.stats_json`,
      rawJson: sql`excluded.raw_json`,
    }));
  } else if (payload.kind === 'chapters') {
    const rows = items.map((c) => ({
      id: String(c.id),
      mangaId: String(c.manga_id),
      volume: c.volume != null ? String(c.volume) : null,
      chapter: c.chapter != null ? String(c.chapter) : null,
      title: c.title != null ? String(c.title) : null,
      lang: c.lang != null ? String(c.lang) : null,
      pagesCount: Number(c.pages_count || 0),
      publishAt: c.publish_at ? String(c.publish_at) : null,
      updatedAt: c.updated_at ? String(c.updated_at) : null,
      rawJson: JSON.stringify(c.raw_json ?? c),
    }));
    await upsertInChunks(chapters, rows, chapters.id, () => ({
      volume: sql`excluded.volume`,
      chapter: sql`excluded.chapter`,
      title: sql`excluded.title`,
      lang: sql`excluded.lang`,
      pagesCount: sql`excluded.pages_count`,
      publishAt: sql`excluded.publish_at`,
      updatedAt: sql`excluded.updated_at`,
      rawJson: sql`excluded.raw_json`,
    }));
  }
}

export default async function (post) {
  const doc = post?.document;
  if (!doc || !post?.chat?.id) return;

  const allowedChannel = await getSetting('storage_channel_id');
  if (!allowedChannel || String(post.chat.id) !== String(allowedChannel)) {
    return;
  }

  const header = parseHeader(post.caption);
  if (!header || !header.t) return;

  if (header.t === 'batch' && header.k !== 'pages') {
    await ingestBatch(doc.file_id);
    return;
  }

  if (header.t === 'pg' && header.p) {
    // Telegram delivers THIS bot's own reusable file_id + global file_unique_id straight in channel_post.
    await db
      .insert(pages)
      .values({
        mdPageId: String(header.p),
        chapterId: String(header.c || ''),
        mangaId: String(header.m || ''),
        malId: header.mal != null ? Number(header.mal) : null,
        quality: String(header.q || 'data'),
        pageIndex: Number(header.i || 0),
        filename: String(header.fn || doc.file_name || ''),
        byteSize: Number(header.sz || doc.file_size || 0),
        tgChannelId: Number(post.chat.id),
        tgMsgId: Number(post.message_id),
        tgFileId: String(doc.file_id),
        tgFileUniqueId: String(doc.file_unique_id),
      })
      .onConflictDoUpdate({
        target: pages.mdPageId,
        set: {
          tgChannelId: Number(post.chat.id),
          tgMsgId: Number(post.message_id),
          tgFileId: String(doc.file_id),
          tgFileUniqueId: String(doc.file_unique_id),
        },
      })
      .run();
    return;
  }

  if (header.t === 'cv' && header.cv) {
    await db
      .insert(covers)
      .values({
        id: String(header.cv),
        mangaId: String(header.m || ''),
        malId: header.mal != null ? Number(header.mal) : null,
        volume: header.v ? String(header.v) : null,
        filename: String(header.fn || doc.file_name || ''),
        tgChannelId: Number(post.chat.id),
        tgMsgId: Number(post.message_id),
        tgFileId: String(doc.file_id),
        tgFileUniqueId: String(doc.file_unique_id),
      })
      .onConflictDoUpdate({
        target: covers.id,
        set: {
          tgChannelId: Number(post.chat.id),
          tgMsgId: Number(post.message_id),
          tgFileId: String(doc.file_id),
          tgFileUniqueId: String(doc.file_unique_id),
        },
      })
      .run();
  }
}
