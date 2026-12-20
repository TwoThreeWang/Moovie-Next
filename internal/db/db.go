// Package db 负责数据库连接和表结构迁移。
package db

import (
	"context"
	"embed"
	"fmt"
	"io/fs"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed migrations/*.sql
var migrationFiles embed.FS

// Pool 是全站共用的连接池类型。
type Pool = pgxpool.Pool

// Querier 是 Pool 和事务都满足的最小接口，Store 只依赖它。
type Querier interface {
	Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error)
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
	QueryRow(ctx context.Context, sql string, args ...any) pgx.Row
}

// Options 是打开连接池时的可选项。
type Options struct {
	MaxConns int
	// SearchPath 非空时，每个连接都把它设为 search_path。测试用它把各个包隔离到独立的 schema。
	SearchPath string
}

// Open 创建连接池并确认数据库可用。
func Open(ctx context.Context, url string, options Options) (*Pool, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, fmt.Errorf("解析数据库地址: %w", err)
	}
	if options.MaxConns > 0 {
		cfg.MaxConns = int32(options.MaxConns)
	}
	if options.SearchPath != "" {
		cfg.ConnConfig.RuntimeParams["search_path"] = options.SearchPath
	}
	cfg.MaxConnIdleTime = 5 * time.Minute
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("创建连接池: %w", err)
	}
	pingCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := pool.Ping(pingCtx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("连接数据库: %w", err)
	}
	return pool, nil
}

var schemaName = regexp.MustCompile(`^[a-z_][a-z0-9_]{0,40}$`)

// OpenApp 按应用配置打开连接池。schema 非空时先确保它存在，并让所有连接默认使用它。
func OpenApp(ctx context.Context, url, schema string, maxConns int) (*Pool, error) {
	options := Options{MaxConns: maxConns}
	if schema != "" {
		if !schemaName.MatchString(schema) {
			return nil, fmt.Errorf("DB_SCHEMA 只能用小写字母、数字和下划线: %q", schema)
		}
		bootstrap, err := Open(ctx, url, Options{MaxConns: 1})
		if err != nil {
			return nil, err
		}
		_, err = bootstrap.Exec(ctx, `CREATE SCHEMA IF NOT EXISTS `+schema)
		bootstrap.Close()
		if err != nil {
			return nil, fmt.Errorf("创建 schema %s: %w", schema, err)
		}
		options.SearchPath = schema + ",public"
	}
	return Open(ctx, url, options)
}

// migrateLockKey 是迁移用的咨询锁编号，保证多个进程同时启动时只有一个在建表。
const migrateLockKey = 7226001

// Migrate 按文件名顺序执行还没执行过的迁移。
func Migrate(ctx context.Context, pool *Pool) error {
	conn, err := pool.Acquire(ctx)
	if err != nil {
		return err
	}
	defer conn.Release()
	// CONCURRENTLY 建索引会等待旧事务的快照。阻塞式 advisory_lock
	// 本身持有快照，可能和正在建索引的迁移互相等待。
	for {
		var acquired bool
		if err := conn.QueryRow(ctx, `SELECT pg_try_advisory_lock($1)`, migrateLockKey).Scan(&acquired); err != nil {
			return fmt.Errorf("获取迁移锁: %w", err)
		}
		if acquired {
			break
		}
		select {
		case <-ctx.Done():
			return fmt.Errorf("获取迁移锁: %w", ctx.Err())
		case <-time.After(100 * time.Millisecond):
		}
	}
	defer conn.Exec(context.WithoutCancel(ctx), `SELECT pg_advisory_unlock($1)`, migrateLockKey)

	// 扩展装在 public 里，所有 schema 共用。
	for _, extension := range []string{"pg_trgm", "vector"} {
		if _, err := conn.Exec(ctx, `CREATE EXTENSION IF NOT EXISTS `+extension+` WITH SCHEMA public`); err != nil {
			return fmt.Errorf("启用扩展 %s: %w", extension, err)
		}
	}
	if _, err := conn.Exec(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
version text PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT now())`); err != nil {
		return fmt.Errorf("创建迁移记录表: %w", err)
	}
	names, err := fs.Glob(migrationFiles, "migrations/*.sql")
	if err != nil {
		return err
	}
	sort.Strings(names)
	for _, name := range names {
		version := strings.TrimSuffix(strings.TrimPrefix(name, "migrations/"), ".sql")
		var applied bool
		if err := conn.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM schema_migrations WHERE version = $1)`, version).Scan(&applied); err != nil {
			return err
		}
		if applied {
			continue
		}
		body, err := migrationFiles.ReadFile(name)
		if err != nil {
			return err
		}
		sqlText := string(body)
		// CREATE INDEX CONCURRENTLY 不能在事务或多语句块里执行；文件首行标注 -- moovie:no-tx 时逐条非事务执行。
		if strings.HasPrefix(strings.TrimSpace(sqlText), "-- moovie:no-tx") {
			for _, stmt := range splitSQLStatements(sqlText) {
				if err := dropInvalidConcurrentIndex(ctx, conn, stmt); err != nil {
					return fmt.Errorf("清理无效索引 %s: %w", version, err)
				}
				if _, err := conn.Exec(ctx, stmt); err != nil {
					return fmt.Errorf("执行迁移 %s: %w", version, err)
				}
			}
			if _, err := conn.Exec(ctx, `INSERT INTO schema_migrations (version) VALUES ($1)`, version); err != nil {
				return fmt.Errorf("记录迁移 %s: %w", version, err)
			}
			continue
		}
		tx, err := conn.Begin(ctx)
		if err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, sqlText); err != nil {
			tx.Rollback(ctx)
			return fmt.Errorf("执行迁移 %s: %w", version, err)
		}
		if _, err := tx.Exec(ctx, `INSERT INTO schema_migrations (version) VALUES ($1)`, version); err != nil {
			tx.Rollback(ctx)
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return fmt.Errorf("提交迁移 %s: %w", version, err)
		}
	}
	return nil
}

// splitSQLStatements 按顶层分号拆分 SQL 语句，跳过字符串、引用标识符和注释里的分号。
func splitSQLStatements(sqlText string) []string {
	var (
		out      []string
		start    int
		quote    byte
		escaped  bool
		dollar   string
		inLine   bool
		blocks   int
		hasToken bool
	)
	for i := 0; i < len(sqlText); i++ {
		ch := sqlText[i]
		next := byte(0)
		if i+1 < len(sqlText) {
			next = sqlText[i+1]
		}
		switch {
		case inLine:
			if ch == '\n' {
				inLine = false
			}
		case blocks > 0:
			if ch == '*' && next == '/' {
				blocks--
				i++
			} else if ch == '/' && next == '*' {
				blocks++
				i++
			}
		case dollar != "":
			if strings.HasPrefix(sqlText[i:], dollar) {
				i += len(dollar) - 1
				dollar = ""
			}
		case quote != 0:
			if escaped && ch == '\\' && i+1 < len(sqlText) {
				i++
			} else if ch == quote {
				if next == quote {
					i++
				} else {
					quote = 0
					escaped = false
				}
			}
		default:
			if ch == '-' && next == '-' {
				inLine = true
				i++
			} else if ch == '/' && next == '*' {
				blocks = 1
				i++
			} else if ch == '\'' || ch == '"' {
				quote = ch
				escaped = ch == '\'' && i > 0 && (sqlText[i-1] == 'E' || sqlText[i-1] == 'e') && (i == 1 || !sqlIdentByte(sqlText[i-2]))
				hasToken = true
			} else if ch == '$' && (i == 0 || !sqlIdentByte(sqlText[i-1])) {
				dollar = sqlDollarDelimiter(sqlText[i:])
				if dollar != "" {
					i += len(dollar) - 1
				}
				hasToken = true
			} else if ch == ';' {
				if hasToken {
					out = append(out, strings.TrimSpace(sqlText[start:i]))
				}
				start = i + 1
				hasToken = false
			} else if ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n' {
				hasToken = true
			}
		}
	}
	if hasToken {
		out = append(out, strings.TrimSpace(sqlText[start:]))
	}
	return out
}

func sqlIdentByte(ch byte) bool {
	return ch == '_' || ch == '$' || ch >= 128 || ch >= '0' && ch <= '9' || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z'
}

// sqlDollarDelimiter 识别 $$ 与 $tag$。位置参数 $1 和标识符中的 $ 不属于引用。
func sqlDollarDelimiter(s string) string {
	if len(s) < 2 || s[0] != '$' || s[1] >= '0' && s[1] <= '9' {
		return ""
	}
	for i := 1; i < len(s); i++ {
		if s[i] == '$' {
			return s[:i+1]
		}
		if !sqlIdentByte(s[i]) {
			return ""
		}
	}
	return ""
}

var concurrentCreateIndexRe = regexp.MustCompile(`(?is)\bCREATE\s+(?:UNIQUE\s+)?INDEX\s+CONCURRENTLY\s+IF\s+NOT\s+EXISTS\s+([a-zA-Z_][a-zA-Z0-9_]*)\b`)

// dropInvalidConcurrentIndex 自动清理上次 CONCURRENTLY 建索引中断留下的 INVALID 索引，防止 IF NOT EXISTS 静默跳过。
func dropInvalidConcurrentIndex(ctx context.Context, conn *pgxpool.Conn, stmt string) error {
	match := concurrentCreateIndexRe.FindStringSubmatch(stmt)
	if len(match) < 2 {
		return nil
	}
	name := match[1]
	var invalid bool
	err := conn.QueryRow(ctx, `SELECT EXISTS (
SELECT 1 FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema() AND c.relname = $1 AND NOT i.indisvalid)`, name).Scan(&invalid)
	if err != nil || !invalid {
		return err
	}
	_, err = conn.Exec(ctx, `DROP INDEX CONCURRENTLY IF EXISTS `+pgx.Identifier{name}.Sanitize())
	return err
}

// InTx 在事务里运行 fn，出错回滚，成功提交。
func InTx(ctx context.Context, pool *Pool, fn func(tx pgx.Tx) error) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	if err := fn(tx); err != nil {
		tx.Rollback(context.WithoutCancel(ctx))
		return err
	}
	return tx.Commit(ctx)
}

// IsUniqueViolation 判断错误是不是唯一约束冲突。
func IsUniqueViolation(err error) bool {
	var pgErr *pgconn.PgError
	return asPgError(err, &pgErr) && pgErr.Code == "23505"
}

func asPgError(err error, target **pgconn.PgError) bool {
	for err != nil {
		if pgErr, ok := err.(*pgconn.PgError); ok {
			*target = pgErr
			return true
		}
		unwrapper, ok := err.(interface{ Unwrap() error })
		if !ok {
			return false
		}
		err = unwrapper.Unwrap()
	}
	return false
}
