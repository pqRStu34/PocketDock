import { table, integer, text, index } from 'sdk/db';

// Zero-env configuration & admin lock (Telegram Serverless has no process.env).
export const settings = table('settings', {
  key: text('key').primaryKey(),
  value: text('value').notNull(),
});

// Full MangaDex tag dictionary (no foreign keys in Telegram Serverless SQLite).
export const tags = table('tags', {
  id: text('id').primaryKey(),
  name: text('name').notNull(),
  groupName: text('group_name').notNull().default(''),
  rawJson: text('raw_json').notNull(),
});

// Lossless manga records + indexed MyAnimeList ID for fast lookup.
export const manga = table('manga', {
  id: text('id').primaryKey(),
  title: text('title').notNull(),
  malId: integer('mal_id'),
  malSource: text('mal_source'),
  anilistId: text('anilist_id'),
  status: text('status'),
  year: integer('year'),
  contentRating: text('content_rating'),
  originalLanguage: text('original_language'),
  createdAt: text('created_at'),
  updatedAt: text('updated_at'),
  statsJson: text('stats_json'),
  rawJson: text('raw_json').notNull(),
}, (t) => ({
  byMal: index('idx_manga_mal').on(t.malId),
  byUpdated: index('idx_manga_updated').on(t.updatedAt),
}));

// Cover image mappings storing THIS Serverless bot's own reusable file_id + global file_unique_id.
export const covers = table('covers', {
  id: text('id').primaryKey(),
  mangaId: text('manga_id').notNull(),
  malId: integer('mal_id'),
  volume: text('volume'),
  filename: text('filename').notNull(),
  tgChannelId: integer('tg_channel_id'),
  tgMsgId: integer('tg_msg_id'),
  tgFileId: text('tg_file_id'),
  tgFileUniqueId: text('tg_file_unique_id'),
}, (t) => ({
  byManga: index('idx_covers_manga').on(t.mangaId),
  byUnique: index('idx_covers_unique').on(t.tgFileUniqueId),
}));

// Lossless chapter records (defaults to English-only from Python uploader).
export const chapters = table('chapters', {
  id: text('id').primaryKey(),
  mangaId: text('manga_id').notNull(),
  volume: text('volume'),
  chapter: text('chapter'),
  title: text('title'),
  lang: text('lang'),
  pagesCount: integer('pages_count').notNull().default(0),
  publishAt: text('publish_at'),
  updatedAt: text('updated_at'),
  rawJson: text('raw_json').notNull(),
}, (t) => ({
  byManga: index('idx_chapters_manga').on(t.mangaId),
  byLang: index('idx_chapters_lang').on(t.lang),
}));

// Bidirectional mapping: canonical md_page_id <-> tg_file_unique_id / tg_file_id / tg_msg_id.
export const pages = table('pages', {
  mdPageId: text('md_page_id').primaryKey(),
  chapterId: text('chapter_id').notNull(),
  mangaId: text('manga_id').notNull(),
  malId: integer('mal_id'),
  quality: text('quality').notNull(),
  pageIndex: integer('page_index').notNull(),
  filename: text('filename').notNull(),
  byteSize: integer('byte_size').notNull().default(0),
  tgChannelId: integer('tg_channel_id'),
  tgMsgId: integer('tg_msg_id'),
  tgFileId: text('tg_file_id'),
  tgFileUniqueId: text('tg_file_unique_id'),
}, (t) => ({
  byChapter: index('idx_pages_chapter').on(t.chapterId),
  byManga: index('idx_pages_manga').on(t.mangaId),
  byMal: index('idx_pages_mal').on(t.malId),
  byUnique: index('idx_pages_unique').on(t.tgFileUniqueId),
}));
