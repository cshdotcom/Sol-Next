const {Database} = require("bun:sqlite");
// The desktop host uses this subset of better-sqlite3. Bun ships SQLite on Android.
class LocalDb extends Database {
  constructor(file, opts = {}) {
    super(file, {readonly:!!opts.readonly, create:!opts.readonly && !opts.fileMustExist});
  }
  pragma(sql,opts={}) {
    const rows = this.query("PRAGMA "+sql).all();
    return opts.simple ? Object.values(rows[0]??{})[0] : rows;
  }
  defaultSafeIntegers(){return this;}
}
module.exports = LocalDb;
