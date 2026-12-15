//! TL-B display decoding of TON Connect `signData` cells.
//!
//! A `signData` request of type `cell` carries a one-root cell `BoC` and the
//! TL-B schema that describes it; the schema's last declaration is the root.
//! [`decode_sign_data_cell`] interprets a bounded subset of TL-B, reads the
//! cell with exactly that declaration (its tag must match; other constructors
//! of the same type serve only nested uses of the type) and lists its fields in
//! cell order for display. Both inputs come from the dApp:
//! every size is checked before a read or an allocation, parsing and decoding
//! are bounded in nesting, work and output, and any failure discards the
//! partial result. Signing never depends on the decoding.
//!
//! Supported: constructor tags `#hex`, `#hex_`, `#_`, `$bits`, `$_` and a bare
//! `_` constructor; fields `name:Type`, `_:Type`, anonymous types and
//! `^[ … ]` cells; conditional fields `flag?Type` and `(flag . bit)?Type`;
//! `{ a op b }` constraints over `+` and `*`; `{n:#}` and `{X:Type}`
//! parameters; `#`, `## n`, `#< n`, `#<= n`, `uintN`, `intN`, `bitsN` and
//! their applied forms; `Bool`, `Maybe`, `Either`, `Both`, `VarUInteger`,
//! `VarInteger`, `Coins`, `Grams`, `MsgAddress`, `MsgAddressInt`,
//! `MsgAddressExt`, `Cell`, `Any`, `^Type`; and every type the schema itself
//! declares, which shadows a builtin of the same name.

use std::collections::HashSet;
use std::rc::Rc;

use num_bigint::{BigInt, BigUint};
use ton::ton_core::cell::{BoC, CellParser, TonCell};
use ton::ton_core::traits::tlb::TLB as _;
use ton_connect_core::{CellBoc, FriendlyAddress, RawAccountAddress};

/// One decoded field of a `signData` cell.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectSignDataCellField {
    /// Nesting level: 0 for the root's fields; entries after a structure entry
    /// with a greater depth are its sub-fields.
    pub depth: u32,
    /// The field name exactly as the schema names it (`_` when unnamed).
    pub name: String,
    /// The display value; for a structure, its constructor name (empty for `_`).
    pub value: String,
}

/// Why a `signData` cell could not be decoded by its schema.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum TonConnectSignDataCellFailure {
    /// The schema is not valid TL-B text.
    InvalidSchema,
    /// The schema uses a construct the decoder does not support.
    UnsupportedSchema,
    /// The cell is not a valid one-root `BoC` or contains an exotic cell.
    InvalidCell,
    /// No constructor tag of a type matches the cell.
    TagMismatch,
    /// A `{ … }` constraint or a `#<`/`#<=` bound does not hold.
    ConstraintViolated,
    /// Bits or references remain after the schema is fully read.
    TrailingData,
    /// The cell ends before the schema is fully read.
    TruncatedCell,
    /// A size, nesting, work, or output bound was exceeded.
    LimitExceeded,
}

/// The result of decoding a `signData` cell by its TL-B schema.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum TonConnectSignDataCellDecoding {
    /// The cell matches the schema exactly.
    Decoded {
        /// The root declaration's fields in cell order.
        fields: Vec<TonConnectSignDataCellField>,
    },
    /// The cell cannot be shown by its schema; no field is reported.
    NotDecodable {
        /// The typed reason.
        failure: TonConnectSignDataCellFailure,
        /// A short diagnostic for logs; it echoes at most 32 characters of input.
        detail: String,
    },
}

/// Longest accepted schema text in bytes, checked before lexing.
const MAX_SCHEMA_BYTES: usize = 16_384;
/// Most tokens one schema may contain.
const MAX_TOKENS: usize = 4_096;
/// Most declarations one schema may contain.
const MAX_DECLARATIONS: usize = 128;
/// Most parameters, fields, and constraints one declaration may contain.
const MAX_FIELDS_PER_DECLARATION: usize = 64;
/// Deepest nesting of parentheses, brackets, references, and operators in the schema text.
const MAX_PARSE_NESTING: usize = 32;
/// Deepest nesting of type instantiations while decoding.
const MAX_DECODE_DEPTH: u32 = 32;
/// Decoding steps one call may take (fields, types, constructor probes).
const MAX_STEPS: u32 = 20_000;
/// Most entries one result may contain.
const MAX_FIELDS: usize = 256;
/// Most bytes of names and values one result may contain.
const MAX_OUTPUT_BYTES: usize = 32_768;
/// Most distinct cells one `Cell`/`Any` value may contain, checked before it is serialized.
const MAX_CELL_VALUE_CELLS: usize = 256;
/// Longest constructor tag in bits.
const MAX_TAG_BITS: usize = 64;
/// Widest `uint` in bits.
const MAX_UINT_BITS: u64 = 256;
/// Widest `int` in bits.
const MAX_INT_BITS: u64 = 257;
/// Longest constant `bits` width; a cell holds at most 1023 data bits.
const MAX_BITS: u64 = 1023;
/// Widest `## n` in bits.
const MAX_NAT_BITS: u64 = 64;
/// Largest `n` of `VarUInteger n` and `VarInteger n`.
const MAX_VAR_INTEGER_BYTES: u64 = 32;
/// Most input characters one diagnostic echoes.
const DETAIL_ECHO_CHARS: usize = 32;

/// Decodes a `signData` cell by the last declaration of its TL-B schema.
///
/// `schema` and `cell` are the strings of a `cell` payload exactly as received;
/// `testnet` selects the test-only flag of friendly addresses. The result is
/// the full field list or a typed failure, never a partial list.
pub(crate) fn decode_sign_data_cell(
    schema: &str,
    cell: &str,
    testnet: bool,
) -> TonConnectSignDataCellDecoding {
    match decode(schema, cell, testnet) {
        Ok(fields) => TonConnectSignDataCellDecoding::Decoded { fields },
        Err(Failure { kind, detail }) => TonConnectSignDataCellDecoding::NotDecodable {
            failure: kind,
            detail,
        },
    }
}

fn decode(schema: &str, cell: &str, testnet: bool) -> Outcome<Vec<TonConnectSignDataCellField>> {
    if schema.len() > MAX_SCHEMA_BYTES {
        return Err(limit("schema is longer than 16384 bytes"));
    }
    let tokens = tokenize(schema)?;
    let schema = parse_schema(&tokens)?;
    let boc = CellBoc::try_from(cell).map_err(|_| invalid_cell("cell is not a one-root BoC"))?;
    let root = TonCell::from_boc(boc.as_bytes().to_vec())
        .map_err(|_| invalid_cell("cell is not a one-root BoC"))?;
    if root.cell_type().is_exotic() {
        return Err(invalid_cell("exotic cells are not decodable"));
    }
    let mut decoder = Decoder {
        schema: &schema,
        testnet,
        steps: 0,
        output: Vec::new(),
        output_bytes: 0,
    };
    let mut parser = root.parser();
    let root = schema.root()?;
    let _ = decoder.decode_constructor(
        &mut parser,
        root,
        &[],
        &Env::default(),
        Place {
            name: "",
            depth: 0,
            level: 0,
        },
        false,
    )?;
    ensure_empty(&mut parser)?;
    Ok(decoder.output)
}

/// An internal decoding failure; it becomes `NotDecodable`.
#[derive(Debug)]
struct Failure {
    kind: TonConnectSignDataCellFailure,
    detail: String,
}

type Outcome<T> = Result<T, Failure>;

fn failure(kind: TonConnectSignDataCellFailure, detail: impl Into<String>) -> Failure {
    Failure {
        kind,
        detail: detail.into(),
    }
}

fn invalid(detail: impl Into<String>) -> Failure {
    failure(TonConnectSignDataCellFailure::InvalidSchema, detail)
}

fn unsupported(detail: impl Into<String>) -> Failure {
    failure(TonConnectSignDataCellFailure::UnsupportedSchema, detail)
}

fn invalid_cell(detail: impl Into<String>) -> Failure {
    failure(TonConnectSignDataCellFailure::InvalidCell, detail)
}

fn truncated(detail: impl Into<String>) -> Failure {
    failure(TonConnectSignDataCellFailure::TruncatedCell, detail)
}

fn limit(detail: impl Into<String>) -> Failure {
    failure(TonConnectSignDataCellFailure::LimitExceeded, detail)
}

fn tag_mismatch(type_name: &str) -> Failure {
    failure(
        TonConnectSignDataCellFailure::TagMismatch,
        format!("tag mismatch in {:?}", echo(type_name)),
    )
}

fn truncated_tag(type_name: &str) -> Failure {
    truncated(format!("cell ends before a tag of {:?}", echo(type_name)))
}

/// At most `DETAIL_ECHO_CHARS` characters of untrusted input for a diagnostic.
fn echo(text: &str) -> String {
    text.chars().take(DETAIL_ECHO_CHARS).collect()
}

// ---------------------------------------------------------------------------
// Lexer
// ---------------------------------------------------------------------------

/// A constructor tag: `len` bits holding `bits`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Tag {
    bits: u64,
    len: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Token {
    Ident(String),
    Number(u64),
    /// A constructor tag written directly after a constructor name.
    Tag(Tag),
    Colon,
    Semicolon,
    Equals,
    LeftParen,
    RightParen,
    LeftBracket,
    RightBracket,
    LeftBrace,
    RightBrace,
    Caret,
    Tilde,
    Question,
    Dot,
    Plus,
    Star,
    Bang,
    Less,
    LessEq,
    Greater,
    GreaterEq,
    Hash,
    HashHash,
    HashLess,
    HashLessEq,
}

fn tokenize(schema: &str) -> Outcome<Vec<Token>> {
    let mut lexer = Lexer {
        chars: schema.chars().collect(),
        position: 0,
        tokens: Vec::new(),
    };
    lexer.run()?;
    Ok(lexer.tokens)
}

struct Lexer {
    chars: Vec<char>,
    position: usize,
    tokens: Vec<Token>,
}

impl Lexer {
    fn peek(&self, offset: usize) -> Option<char> {
        self.position
            .checked_add(offset)
            .and_then(|index| self.chars.get(index).copied())
    }

    const fn bump(&mut self) {
        self.position = self.position.saturating_add(1);
    }

    fn push(&mut self, token: Token) -> Outcome<()> {
        if self.tokens.len() >= MAX_TOKENS {
            return Err(limit("schema has more than 4096 tokens"));
        }
        self.tokens.push(token);
        Ok(())
    }

    fn run(&mut self) -> Outcome<()> {
        while let Some(current) = self.peek(0) {
            if current.is_whitespace() {
                self.bump();
            } else if current == '/' {
                self.comment()?;
            } else if current.is_ascii_alphabetic() || current == '_' {
                self.identifier()?;
            } else if current.is_ascii_digit() {
                self.number()?;
            } else {
                self.punctuation(current)?;
            }
        }
        Ok(())
    }

    fn comment(&mut self) -> Outcome<()> {
        match self.peek(1) {
            Some('/') => {
                while let Some(current) = self.peek(0) {
                    self.bump();
                    if current == '\n' {
                        break;
                    }
                }
                Ok(())
            }
            Some('*') => {
                self.bump();
                self.bump();
                loop {
                    match (self.peek(0), self.peek(1)) {
                        (Some('*'), Some('/')) => {
                            self.bump();
                            self.bump();
                            return Ok(());
                        }
                        (Some(_), _) => self.bump(),
                        (None, _) => return Err(invalid("unterminated comment")),
                    }
                }
            }
            Some(_) | None => Err(invalid("unexpected '/'")),
        }
    }

    fn identifier(&mut self) -> Outcome<()> {
        let mut name = String::new();
        while let Some(current) = self.peek(0) {
            if !current.is_ascii_alphanumeric() && current != '_' {
                break;
            }
            name.push(current);
            self.bump();
        }
        self.push(Token::Ident(name))?;
        match self.peek(0) {
            Some('#') => self.hex_tag(),
            Some('$') => self.binary_tag(),
            Some(_) | None => Ok(()),
        }
    }

    /// `#hex`, `#hex_` (completion tag) or `#_`, directly after a name.
    fn hex_tag(&mut self) -> Outcome<()> {
        self.bump();
        let mut bits = 0_u64;
        let mut len = 0_usize;
        while let Some(digit) = self.peek(0).and_then(|current| current.to_digit(16)) {
            len = len
                .checked_add(4)
                .filter(|len| *len <= MAX_TAG_BITS)
                .ok_or_else(|| unsupported("constructor tag is longer than 64 bits"))?;
            bits = bits.wrapping_shl(4) | u64::from(digit);
            self.bump();
        }
        let completion = self.peek(0) == Some('_');
        if completion {
            self.bump();
        } else if len == 0 {
            return Err(unsupported("implicit constructor tags are not supported"));
        }
        if completion && len > 0 {
            if bits == 0 {
                return Err(invalid("completion tag has no end bit"));
            }
            let strip = bits.trailing_zeros().saturating_add(1);
            bits = bits.checked_shr(strip).unwrap_or(0);
            len = usize::try_from(strip)
                .ok()
                .and_then(|strip| len.checked_sub(strip))
                .ok_or_else(|| invalid("completion tag has no end bit"))?;
        }
        self.push(Token::Tag(Tag { bits, len }))
    }

    /// `$bits` or `$_`, directly after a name.
    fn binary_tag(&mut self) -> Outcome<()> {
        self.bump();
        if self.peek(0) == Some('_') {
            self.bump();
            return self.push(Token::Tag(Tag { bits: 0, len: 0 }));
        }
        let mut bits = 0_u64;
        let mut len = 0_usize;
        while let Some(digit) = self.peek(0).and_then(|current| current.to_digit(2)) {
            len = len
                .checked_add(1)
                .filter(|len| *len <= MAX_TAG_BITS)
                .ok_or_else(|| unsupported("constructor tag is longer than 64 bits"))?;
            bits = bits.wrapping_shl(1) | u64::from(digit);
            self.bump();
        }
        if len == 0 {
            return Err(invalid("'$' must be followed by binary digits or '_'"));
        }
        self.push(Token::Tag(Tag { bits, len }))
    }

    fn number(&mut self) -> Outcome<()> {
        let mut value = 0_u64;
        while let Some(digit) = self.peek(0).and_then(|current| current.to_digit(10)) {
            value = value
                .checked_mul(10)
                .and_then(|value| value.checked_add(u64::from(digit)))
                .ok_or_else(|| limit("number in schema is too large"))?;
            self.bump();
        }
        self.push(Token::Number(value))
    }

    fn punctuation(&mut self, current: char) -> Outcome<()> {
        let next = self.peek(1);
        let (token, width) = match current {
            ':' => (Token::Colon, 1),
            ';' => (Token::Semicolon, 1),
            '=' => (Token::Equals, 1),
            '(' => (Token::LeftParen, 1),
            ')' => (Token::RightParen, 1),
            '[' => (Token::LeftBracket, 1),
            ']' => (Token::RightBracket, 1),
            '{' => (Token::LeftBrace, 1),
            '}' => (Token::RightBrace, 1),
            '^' => (Token::Caret, 1),
            '~' => (Token::Tilde, 1),
            '?' => (Token::Question, 1),
            '.' => (Token::Dot, 1),
            '+' => (Token::Plus, 1),
            '*' => (Token::Star, 1),
            '!' => (Token::Bang, 1),
            '<' if next == Some('=') => (Token::LessEq, 2),
            '<' => (Token::Less, 1),
            '>' if next == Some('=') => (Token::GreaterEq, 2),
            '>' => (Token::Greater, 1),
            '#' if next == Some('#') => (Token::HashHash, 2),
            '#' if next == Some('<') && self.peek(2) == Some('=') => (Token::HashLessEq, 3),
            '#' if next == Some('<') => (Token::HashLess, 2),
            '#' => (Token::Hash, 1),
            other => return Err(invalid(format!("unexpected character {other:?}"))),
        };
        for _ in 0..width {
            self.bump();
        }
        self.push(token)
    }
}

// ---------------------------------------------------------------------------
// Schema
// ---------------------------------------------------------------------------

struct Schema {
    /// Never empty; the last one is the root.
    declarations: Vec<Declaration>,
}

impl Schema {
    /// The root: exactly the last declaration, not every constructor of its type.
    fn root(&self) -> Outcome<&Declaration> {
        self.declarations
            .last()
            .ok_or_else(|| invalid("schema has no declarations"))
    }

    fn declares(&self, name: &str) -> bool {
        self.declarations
            .iter()
            .any(|declaration| declaration.result == name)
    }
}

struct Declaration {
    constructor: String,
    tag: Tag,
    params: Vec<Param>,
    items: Vec<Item>,
    result: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParamKind {
    Nat,
    Type,
}

struct Param {
    name: String,
    kind: ParamKind,
}

enum Item {
    Field(Field),
    Constraint(Constraint),
    /// An anonymous `^[ … ]` cell whose fields belong to the enclosing level.
    Inline(Vec<Item>),
}

struct Field {
    name: String,
    condition: Option<Condition>,
    ty: TypeExpr,
}

/// `flag?T` (`bit` is `None`) or `(flag . bit)?T`.
struct Condition {
    flag: String,
    bit: Option<u32>,
}

struct Constraint {
    left: NatExpr,
    relation: Relation,
    right: NatExpr,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Relation {
    Equal,
    Less,
    LessEqual,
    Greater,
    GreaterEqual,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SizedKind {
    /// `uint n`, `uintN`, `#`.
    Uint,
    /// `int n`, `intN`.
    Int,
    /// `bits n`, `bitsN`.
    Bits,
    /// `## n`.
    NatBits,
    /// `#< n`.
    NatLess,
    /// `#<= n`.
    NatLessEqual,
}

enum TypeExpr {
    Named(String, Vec<Arg>),
    Ref(Box<TypeExpr>),
    /// A named field's `^[ … ]` cell.
    InlineCell(Vec<Item>),
    Sized(SizedKind, NatExpr),
}

enum Arg {
    Type(TypeExpr),
    Nat(NatExpr),
}

enum NatExpr {
    Const(u64),
    Var(String),
    Add(Box<NatExpr>, Box<NatExpr>),
    Mul(Box<NatExpr>, Box<NatExpr>),
}

/// Rejects widths the decoder cannot read; `constant` widths of `bits` must fit a cell.
fn check_width(kind: SizedKind, width: u64, constant: bool) -> Outcome<()> {
    let supported = match kind {
        SizedKind::Uint => width <= MAX_UINT_BITS,
        SizedKind::Int => (1..=MAX_INT_BITS).contains(&width),
        SizedKind::Bits => !constant || width <= MAX_BITS,
        SizedKind::NatBits => width <= MAX_NAT_BITS,
        SizedKind::NatLess => width > 0,
        SizedKind::NatLessEqual => true,
    };
    if supported {
        Ok(())
    } else {
        Err(unsupported(format!("unsupported width {width}")))
    }
}

/// `uintN`, `intN` and `bitsN` names.
fn sized_name(name: &str) -> Outcome<Option<(SizedKind, u64)>> {
    for (prefix, kind) in [
        ("uint", SizedKind::Uint),
        ("int", SizedKind::Int),
        ("bits", SizedKind::Bits),
    ] {
        let Some(digits) = name.strip_prefix(prefix) else {
            continue;
        };
        if digits.is_empty() || !digits.bytes().all(|byte| byte.is_ascii_digit()) {
            continue;
        }
        let width = digits
            .parse::<u64>()
            .map_err(|_| unsupported(format!("unsupported type {:?}", echo(name))))?;
        check_width(kind, width, true)?;
        return Ok(Some((kind, width)));
    }
    Ok(None)
}

fn parse_schema(tokens: &[Token]) -> Outcome<Schema> {
    let mut parser = Parser {
        tokens,
        position: 0,
        nesting: 0,
        items: 0,
        nat_names: Vec::new(),
    };
    let mut declarations = Vec::new();
    while parser.peek(0).is_some() {
        if declarations.len() >= MAX_DECLARATIONS {
            return Err(limit("schema has more than 128 declarations"));
        }
        declarations.push(parser.declaration()?);
    }
    let schema = Schema { declarations };
    if !schema.root()?.params.is_empty() {
        return Err(unsupported("the root type has parameters"));
    }
    Ok(schema)
}

enum Braced {
    Param(Param),
    Constraint(Constraint),
}

struct Parser<'t> {
    tokens: &'t [Token],
    position: usize,
    nesting: usize,
    /// Items of the current declaration.
    items: usize,
    /// Names that denote numbers in the current declaration.
    nat_names: Vec<&'t str>,
}

impl<'t> Parser<'t> {
    fn peek(&self, offset: usize) -> Option<&'t Token> {
        self.position
            .checked_add(offset)
            .and_then(|index| self.tokens.get(index))
    }

    const fn advance(&mut self, count: usize) {
        self.position = self.position.saturating_add(count);
    }

    fn next(&mut self) -> Option<&'t Token> {
        let token = self.peek(0);
        if token.is_some() {
            self.advance(1);
        }
        token
    }

    fn expect(&mut self, expected: &Token, what: &str) -> Outcome<()> {
        if self.next() == Some(expected) {
            Ok(())
        } else {
            Err(invalid(format!("expected {what}")))
        }
    }

    fn enter(&mut self) -> Outcome<()> {
        self.nesting = self.nesting.saturating_add(1);
        if self.nesting > MAX_PARSE_NESTING {
            return Err(limit("schema nesting is deeper than 32"));
        }
        Ok(())
    }

    const fn leave(&mut self) {
        self.nesting = self.nesting.saturating_sub(1);
    }

    fn count_item(&mut self) -> Outcome<()> {
        self.items = self.items.saturating_add(1);
        if self.items > MAX_FIELDS_PER_DECLARATION {
            return Err(limit("declaration has more than 64 fields"));
        }
        Ok(())
    }

    fn is_nat_name(&self, name: &str) -> bool {
        self.nat_names.contains(&name)
    }

    fn declaration(&mut self) -> Outcome<Declaration> {
        self.items = 0;
        self.nat_names.clear();
        let constructor = match self.next() {
            Some(Token::Ident(name)) => name.clone(),
            Some(Token::Bang) => return Err(unsupported("special constructors")),
            Some(_) | None => return Err(invalid("expected a constructor name")),
        };
        let tag = if let Some(Token::Tag(tag)) = self.peek(0) {
            self.advance(1);
            *tag
        } else if constructor == "_" {
            Tag { bits: 0, len: 0 }
        } else {
            return Err(unsupported("implicit constructor tags are not supported"));
        };
        let mut params = Vec::new();
        let items = self.items_until(&Token::Equals, Some(&mut params))?;
        let result = match self.next() {
            Some(Token::Ident(name)) => name.clone(),
            Some(Token::Tilde) => return Err(unsupported("deduced parameters")),
            Some(_) | None => return Err(invalid("expected a type name after '='")),
        };
        let mut result_args = Vec::new();
        loop {
            match self.next() {
                Some(Token::Semicolon) | None => break,
                Some(Token::Ident(name)) => result_args.push(name.as_str()),
                Some(Token::Tilde) => return Err(unsupported("deduced parameters")),
                Some(Token::LeftParen | Token::Number(_) | Token::Plus | Token::Star) => {
                    return Err(unsupported("computed type arguments"));
                }
                Some(_) => return Err(invalid("unexpected token in a type")),
            }
        }
        let declared = params.iter().map(|param: &Param| param.name.as_str());
        if !result_args.iter().copied().eq(declared) {
            return Err(unsupported(
                "type arguments must be the declared parameters in order",
            ));
        }
        Ok(Declaration {
            constructor,
            tag,
            params,
            items,
            result,
        })
    }

    /// Items up to `end`; `params` is `None` inside a `^[ … ]` cell.
    fn items_until(
        &mut self,
        end: &Token,
        mut params: Option<&mut Vec<Param>>,
    ) -> Outcome<Vec<Item>> {
        let mut items = Vec::new();
        loop {
            match self.peek(0) {
                None => return Err(invalid("declaration is incomplete")),
                Some(token) if token == end => {
                    self.advance(1);
                    return Ok(items);
                }
                Some(Token::LeftBrace) => {
                    self.advance(1);
                    self.count_item()?;
                    match self.braced()? {
                        Braced::Param(param) => {
                            let Some(params) = params.as_deref_mut() else {
                                return Err(unsupported("parameters inside a cell"));
                            };
                            params.push(param);
                        }
                        Braced::Constraint(constraint) => {
                            items.push(Item::Constraint(constraint));
                        }
                    }
                }
                Some(_) => {
                    self.count_item()?;
                    items.push(self.item()?);
                }
            }
        }
    }

    /// `{n:#}`, `{X:Type}` or a constraint; the `{` is consumed.
    fn braced(&mut self) -> Outcome<Braced> {
        if let (Some(Token::Ident(name)), Some(Token::Colon)) = (self.peek(0), self.peek(1)) {
            let kind = match self.peek(2) {
                Some(Token::Hash) => ParamKind::Nat,
                Some(Token::Ident(kind)) if kind == "Type" => ParamKind::Type,
                Some(_) | None => return Err(unsupported("unsupported parameter kind")),
            };
            self.advance(3);
            self.expect(&Token::RightBrace, "'}'")?;
            if kind == ParamKind::Nat {
                self.nat_names.push(name);
            }
            return Ok(Braced::Param(Param {
                name: name.clone(),
                kind,
            }));
        }
        let left = self.nat_sum()?;
        let relation = match self.next() {
            Some(Token::Equals) => Relation::Equal,
            Some(Token::Less) => Relation::Less,
            Some(Token::LessEq) => Relation::LessEqual,
            Some(Token::Greater) => Relation::Greater,
            Some(Token::GreaterEq) => Relation::GreaterEqual,
            Some(Token::Tilde) => return Err(unsupported("deduced parameters")),
            Some(_) | None => return Err(invalid("expected a comparison")),
        };
        let right = self.nat_sum()?;
        self.expect(&Token::RightBrace, "'}'")?;
        Ok(Braced::Constraint(Constraint {
            left,
            relation,
            right,
        }))
    }

    fn item(&mut self) -> Outcome<Item> {
        match (self.peek(0), self.peek(1)) {
            (Some(Token::Ident(name)), Some(Token::Colon)) => {
                self.advance(2);
                let condition = self.condition()?;
                let ty = self.type_term()?;
                if name != "_" {
                    self.nat_names.push(name);
                }
                Ok(Item::Field(Field {
                    name: name.clone(),
                    condition,
                    ty,
                }))
            }
            (Some(Token::Caret), Some(Token::LeftBracket)) => {
                self.advance(2);
                Ok(Item::Inline(self.inline_items()?))
            }
            (Some(Token::LeftBracket), _) => Err(unsupported("records without '^'")),
            (Some(Token::Tilde), _) => Err(unsupported("deduced parameters")),
            _ => Ok(Item::Field(Field {
                name: "_".to_owned(),
                condition: None,
                ty: self.type_term()?,
            })),
        }
    }

    /// The items of `^[ … ]`; the `^[` is consumed.
    fn inline_items(&mut self) -> Outcome<Vec<Item>> {
        self.enter()?;
        let items = self.items_until(&Token::RightBracket, None);
        self.leave();
        items
    }

    fn condition(&mut self) -> Outcome<Option<Condition>> {
        if let (Some(Token::Ident(flag)), Some(Token::Question)) = (self.peek(0), self.peek(1)) {
            self.advance(2);
            return Ok(Some(Condition {
                flag: flag.clone(),
                bit: None,
            }));
        }
        if let (
            Some(Token::LeftParen),
            Some(Token::Ident(flag)),
            Some(Token::Dot),
            Some(Token::Number(bit)),
            Some(Token::RightParen),
            Some(Token::Question),
        ) = (
            self.peek(0),
            self.peek(1),
            self.peek(2),
            self.peek(3),
            self.peek(4),
            self.peek(5),
        ) {
            let bit = u32::try_from(*bit)
                .ok()
                .filter(|bit| *bit < u64::BITS)
                .ok_or_else(|| unsupported("condition bit is above 63"))?;
            self.advance(6);
            return Ok(Some(Condition {
                flag: flag.clone(),
                bit: Some(bit),
            }));
        }
        Ok(None)
    }

    fn type_term(&mut self) -> Outcome<TypeExpr> {
        self.enter()?;
        let term = self.type_term_inner();
        self.leave();
        term
    }

    fn type_term_inner(&mut self) -> Outcome<TypeExpr> {
        match self.next() {
            Some(Token::Caret) => {
                if self.peek(0) == Some(&Token::LeftBracket) {
                    self.advance(1);
                    Ok(TypeExpr::InlineCell(self.inline_items()?))
                } else {
                    Ok(TypeExpr::Ref(Box::new(self.type_term()?)))
                }
            }
            Some(Token::LeftParen) => {
                let term = self.applied()?;
                self.expect(&Token::RightParen, "')'")?;
                Ok(term)
            }
            Some(Token::Hash) => Ok(TypeExpr::Sized(SizedKind::Uint, NatExpr::Const(32))),
            Some(Token::HashHash) => self.sized(SizedKind::NatBits, false),
            Some(Token::HashLess) => self.sized(SizedKind::NatLess, false),
            Some(Token::HashLessEq) => self.sized(SizedKind::NatLessEqual, false),
            Some(Token::Ident(name)) => Ok(match sized_name(name)? {
                Some((kind, width)) => TypeExpr::Sized(kind, NatExpr::Const(width)),
                None => TypeExpr::Named(name.clone(), Vec::new()),
            }),
            Some(Token::LeftBracket) => Err(unsupported("records without '^'")),
            Some(Token::Tilde) => Err(unsupported("deduced parameters")),
            Some(_) | None => Err(invalid("expected a type")),
        }
    }

    /// A sized builtin; `whole` takes the whole expression up to `)`.
    fn sized(&mut self, kind: SizedKind, whole: bool) -> Outcome<TypeExpr> {
        let width = if whole {
            self.nat_sum()?
        } else {
            self.nat_primary()?
        };
        if let NatExpr::Const(width) = width {
            check_width(kind, width, true)?;
        }
        Ok(TypeExpr::Sized(kind, width))
    }

    /// The inside of `( … )`; the `(` is consumed.
    fn applied(&mut self) -> Outcome<TypeExpr> {
        match (self.peek(0), self.peek(1)) {
            (Some(Token::HashHash), _) => {
                self.advance(1);
                return self.sized(SizedKind::NatBits, true);
            }
            (Some(Token::HashLess), _) => {
                self.advance(1);
                return self.sized(SizedKind::NatLess, true);
            }
            (Some(Token::HashLessEq), _) => {
                self.advance(1);
                return self.sized(SizedKind::NatLessEqual, true);
            }
            (Some(Token::Ident(head)), Some(next))
                if matches!(head.as_str(), "uint" | "int" | "bits")
                    && next != &Token::RightParen =>
            {
                let kind = match head.as_str() {
                    "uint" => SizedKind::Uint,
                    "int" => SizedKind::Int,
                    _ => SizedKind::Bits,
                };
                self.advance(1);
                return self.sized(kind, true);
            }
            (Some(Token::Number(_)), _) | (Some(Token::Ident(_)), Some(Token::Star)) => {
                return Err(unsupported("tuples"));
            }
            _ => {}
        }
        let head = self.type_term()?;
        let mut args = Vec::new();
        while !matches!(self.peek(0), Some(Token::RightParen) | None) {
            if args.len() >= MAX_FIELDS_PER_DECLARATION {
                return Err(limit("type has more than 64 arguments"));
            }
            args.push(self.arg()?);
        }
        if args.is_empty() {
            return Ok(head);
        }
        if let TypeExpr::Named(name, existing) = head
            && existing.is_empty()
        {
            return Ok(TypeExpr::Named(name, args));
        }
        Err(invalid("only a type name takes arguments"))
    }

    fn arg(&mut self) -> Outcome<Arg> {
        match self.peek(0) {
            Some(Token::Number(_)) => Ok(Arg::Nat(self.nat_primary()?)),
            Some(Token::Ident(name)) if self.is_nat_name(name) => Ok(Arg::Nat(self.nat_primary()?)),
            Some(Token::LeftParen) if self.parenthesized_nat() => Ok(Arg::Nat(self.nat_primary()?)),
            Some(_) | None => Ok(Arg::Type(self.type_term()?)),
        }
    }

    /// Whether the parenthesized argument at the cursor is arithmetic.
    fn parenthesized_nat(&self) -> bool {
        let mut offset = 0_usize;
        while self.peek(offset) == Some(&Token::LeftParen) {
            offset = offset.saturating_add(1);
        }
        match self.peek(offset) {
            Some(Token::Number(_)) => true,
            Some(Token::Ident(name)) if self.is_nat_name(name) => matches!(
                self.peek(offset.saturating_add(1)),
                Some(Token::Plus | Token::Star | Token::RightParen)
            ),
            Some(_) | None => false,
        }
    }

    fn nat_sum(&mut self) -> Outcome<NatExpr> {
        self.nat_chain(&Token::Plus)
    }

    fn nat_product(&mut self) -> Outcome<NatExpr> {
        self.nat_chain(&Token::Star)
    }

    /// A left-associative chain; every operator counts as one nesting level.
    fn nat_chain(&mut self, operator: &Token) -> Outcome<NatExpr> {
        let operand = |parser: &mut Self| {
            if operator == &Token::Plus {
                parser.nat_product()
            } else {
                parser.nat_primary()
            }
        };
        let mut left = operand(self)?;
        let mut entered = 0_usize;
        let mut result = Ok(());
        while self.peek(0) == Some(operator) {
            self.advance(1);
            if let Err(error) = self.enter() {
                result = Err(error);
                entered = entered.saturating_add(1);
                break;
            }
            entered = entered.saturating_add(1);
            match operand(self) {
                Ok(right) => {
                    left = if operator == &Token::Plus {
                        NatExpr::Add(Box::new(left), Box::new(right))
                    } else {
                        NatExpr::Mul(Box::new(left), Box::new(right))
                    };
                }
                Err(error) => {
                    result = Err(error);
                    break;
                }
            }
        }
        for _ in 0..entered {
            self.leave();
        }
        result.map(|()| left)
    }

    fn nat_primary(&mut self) -> Outcome<NatExpr> {
        self.enter()?;
        let primary = match self.next() {
            Some(Token::Number(value)) => Ok(NatExpr::Const(*value)),
            Some(Token::Ident(name)) => Ok(NatExpr::Var(name.clone())),
            Some(Token::LeftParen) => self
                .nat_sum()
                .and_then(|sum| self.expect(&Token::RightParen, "')'").map(|()| sum)),
            Some(Token::Tilde) => Err(unsupported("deduced parameters")),
            Some(_) | None => Err(invalid("expected a number or a name")),
        };
        self.leave();
        primary
    }
}

// ---------------------------------------------------------------------------
// Decoder
// ---------------------------------------------------------------------------

/// A type argument bound to a parameter, with the environment it is read in.
#[derive(Clone)]
struct Bound<'s> {
    ty: &'s TypeExpr,
    env: Rc<Env<'s>>,
}

/// Numbers and types visible to one constructor instance.
#[derive(Clone, Default)]
struct Env<'s> {
    nats: Vec<(&'s str, u64)>,
    types: Vec<(&'s str, Bound<'s>)>,
}

impl<'s> Env<'s> {
    fn nat(&self, name: &str) -> Option<u64> {
        self.nats
            .iter()
            .rev()
            .find(|(known, _)| *known == name)
            .map(|(_, value)| *value)
    }

    fn ty(&self, name: &str) -> Option<&Bound<'s>> {
        self.types
            .iter()
            .rev()
            .find(|(known, _)| *known == name)
            .map(|(_, bound)| bound)
    }

    fn eval(&self, expr: &NatExpr) -> Outcome<u64> {
        match expr {
            NatExpr::Const(value) => Ok(*value),
            NatExpr::Var(name) => self
                .nat(name)
                .ok_or_else(|| unsupported(format!("{:?} is not a bound number", echo(name)))),
            NatExpr::Add(left, right) => self
                .eval(left)?
                .checked_add(self.eval(right)?)
                .ok_or_else(|| unsupported("arithmetic overflow")),
            NatExpr::Mul(left, right) => self
                .eval(left)?
                .checked_mul(self.eval(right)?)
                .ok_or_else(|| unsupported("arithmetic overflow")),
        }
    }
}

/// Where a decoded value goes: its name, its display depth and its decode nesting.
#[derive(Clone, Copy)]
struct Place<'n> {
    name: &'n str,
    depth: u32,
    level: u32,
}

impl<'n> Place<'n> {
    /// The same entry one decode level deeper.
    const fn deeper(self) -> Self {
        Place {
            level: self.level.saturating_add(1),
            ..self
        }
    }

    /// A sub-field of this entry.
    const fn child(self, name: &'n str) -> Self {
        Place {
            name,
            depth: self.depth.saturating_add(1),
            level: self.level.saturating_add(1),
        }
    }
}

/// Which `MsgAddress` constructors a type admits.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum AddressKinds {
    Any,
    Internal,
    External,
}

struct Decoder<'s> {
    schema: &'s Schema,
    testnet: bool,
    steps: u32,
    output: Vec<TonConnectSignDataCellField>,
    output_bytes: usize,
}

impl<'s> Decoder<'s> {
    fn step(&mut self) -> Outcome<()> {
        self.steps = self.steps.saturating_add(1);
        if self.steps > MAX_STEPS {
            return Err(limit("decoding takes more than 20000 steps"));
        }
        Ok(())
    }

    fn ensure_room(&self, bytes: usize) -> Outcome<()> {
        if self.output.len() >= MAX_FIELDS {
            return Err(limit("result has more than 256 fields"));
        }
        if self
            .output_bytes
            .checked_add(bytes)
            .is_none_or(|total| total > MAX_OUTPUT_BYTES)
        {
            return Err(limit("result is longer than 32768 bytes"));
        }
        Ok(())
    }

    fn push(&mut self, place: Place<'_>, value: String) -> Outcome<()> {
        let bytes = place.name.len().saturating_add(value.len());
        self.ensure_room(bytes)?;
        self.output_bytes = self.output_bytes.saturating_add(bytes);
        self.output.push(TonConnectSignDataCellField {
            depth: place.depth,
            name: place.name.to_owned(),
            value,
        });
        Ok(())
    }

    /// Decodes one value of `ty`; returns its number when it binds one.
    fn decode_type(
        &mut self,
        parser: &mut CellParser<'_>,
        ty: &'s TypeExpr,
        env: &Env<'s>,
        place: Place<'_>,
    ) -> Outcome<Option<u64>> {
        self.step()?;
        if place.level > MAX_DECODE_DEPTH {
            return Err(limit("cell nesting is deeper than 32"));
        }
        match ty {
            TypeExpr::Sized(kind, width) => {
                let width = env.eval(width)?;
                self.decode_sized(parser, *kind, width, place)
            }
            TypeExpr::Ref(inner) => {
                let child = next_ref(parser)?;
                let mut child_parser = child.parser();
                let value = self.decode_type(&mut child_parser, inner, env, place.deeper())?;
                ensure_empty(&mut child_parser)?;
                Ok(value)
            }
            TypeExpr::InlineCell(items) => {
                self.push(place, String::new())?;
                let child = next_ref(parser)?;
                let mut child_parser = child.parser();
                let mut scope = env.clone();
                self.decode_items(&mut child_parser, items, &mut scope, "_", place.child(""))?;
                ensure_empty(&mut child_parser)?;
                Ok(None)
            }
            TypeExpr::Named(name, args) => {
                if args.is_empty()
                    && let Some(bound) = env.ty(name)
                {
                    let bound = bound.clone();
                    return self.decode_type(parser, bound.ty, &bound.env, place.deeper());
                }
                if self.schema.declares(name) {
                    return self.decode_declared(parser, name, args, env, place, true);
                }
                self.decode_builtin(parser, name, args, env, place)
            }
        }
    }

    /// Decodes a schema-declared type; `emit` pushes its structure entry.
    fn decode_declared(
        &mut self,
        parser: &mut CellParser<'_>,
        type_name: &str,
        args: &'s [Arg],
        env: &Env<'s>,
        place: Place<'_>,
        emit: bool,
    ) -> Outcome<Option<u64>> {
        let bits_left = bits_left(parser)?;
        let mut chosen = None;
        let mut fits = false;
        for declaration in &self.schema.declarations {
            if declaration.result != type_name {
                continue;
            }
            self.step()?;
            if declaration.tag.len > bits_left {
                continue;
            }
            fits = true;
            let mut probe = parser.clone();
            if read_u64(&mut probe, declaration.tag.len)? != declaration.tag.bits {
                continue;
            }
            if chosen.is_some() {
                return Err(unsupported(format!(
                    "ambiguous constructor tags in {:?}",
                    echo(type_name)
                )));
            }
            chosen = Some(declaration);
        }
        let Some(declaration) = chosen else {
            return Err(if fits {
                tag_mismatch(type_name)
            } else {
                truncated_tag(type_name)
            });
        };
        self.decode_constructor(parser, declaration, args, env, place, emit)
    }

    /// Reads the tag of `declaration`, then its items; `emit` pushes its structure entry.
    fn decode_constructor(
        &mut self,
        parser: &mut CellParser<'_>,
        declaration: &'s Declaration,
        args: &'s [Arg],
        env: &Env<'s>,
        place: Place<'_>,
        emit: bool,
    ) -> Outcome<Option<u64>> {
        let type_name = declaration.result.as_str();
        if declaration.tag.len > bits_left(parser)? {
            return Err(truncated_tag(type_name));
        }
        if read_u64(parser, declaration.tag.len)? != declaration.tag.bits {
            return Err(tag_mismatch(type_name));
        }
        if args.len() != declaration.params.len() {
            return Err(unsupported(format!(
                "wrong number of arguments for {:?}",
                echo(type_name)
            )));
        }
        let mut inner = Env::default();
        let mut captured: Option<Rc<Env<'s>>> = None;
        for (param, arg) in declaration.params.iter().zip(args) {
            match (param.kind, arg) {
                (ParamKind::Nat, Arg::Nat(expr)) => {
                    inner.nats.push((param.name.as_str(), env.eval(expr)?));
                }
                (ParamKind::Type, Arg::Type(ty)) => {
                    self.step()?;
                    let env = Rc::clone(captured.get_or_insert_with(|| Rc::new(env.clone())));
                    inner.types.push((param.name.as_str(), Bound { ty, env }));
                }
                (ParamKind::Nat, Arg::Type(_)) | (ParamKind::Type, Arg::Nat(_)) => {
                    return Err(unsupported(format!(
                        "argument kind mismatch for {:?}",
                        echo(type_name)
                    )));
                }
            }
        }
        let items_place = if emit {
            let constructor = if declaration.constructor == "_" {
                String::new()
            } else {
                declaration.constructor.clone()
            };
            self.push(place, constructor)?;
            place.child("")
        } else {
            place.deeper()
        };
        self.decode_items(
            parser,
            &declaration.items,
            &mut inner,
            &declaration.constructor,
            items_place,
        )?;
        Ok(None)
    }

    /// Decodes the items of one constructor at `place.depth`.
    fn decode_items(
        &mut self,
        parser: &mut CellParser<'_>,
        items: &'s [Item],
        env: &mut Env<'s>,
        constructor: &str,
        place: Place<'_>,
    ) -> Outcome<()> {
        for item in items {
            self.step()?;
            match item {
                Item::Field(field) => {
                    if let Some(condition) = &field.condition
                        && !condition_holds(condition, env)?
                    {
                        continue;
                    }
                    let field_place = Place {
                        name: &field.name,
                        ..place
                    };
                    let value = self.decode_type(parser, &field.ty, env, field_place)?;
                    if let Some(value) = value
                        && field.name != "_"
                    {
                        env.nats.push((field.name.as_str(), value));
                    }
                }
                Item::Constraint(constraint) => {
                    if !constraint_holds(constraint, env)? {
                        return Err(failure(
                            TonConnectSignDataCellFailure::ConstraintViolated,
                            format!("constraint failed in {:?}", echo(constructor)),
                        ));
                    }
                }
                Item::Inline(items) => {
                    if place.level >= MAX_DECODE_DEPTH {
                        return Err(limit("cell nesting is deeper than 32"));
                    }
                    let child = next_ref(parser)?;
                    let mut child_parser = child.parser();
                    self.decode_items(&mut child_parser, items, env, constructor, place.deeper())?;
                    ensure_empty(&mut child_parser)?;
                }
            }
        }
        Ok(())
    }

    fn decode_sized(
        &mut self,
        parser: &mut CellParser<'_>,
        kind: SizedKind,
        width: u64,
        place: Place<'_>,
    ) -> Outcome<Option<u64>> {
        check_width(kind, width, false)?;
        match kind {
            SizedKind::Uint | SizedKind::NatBits => {
                let (text, value) = read_uint(parser, width_of(width)?)?;
                self.push(place, text)?;
                Ok(value)
            }
            SizedKind::Int => {
                let text = read_int(parser, width_of(width)?)?;
                self.push(place, text)?;
                Ok(None)
            }
            SizedKind::Bits => {
                let text = read_bit_string(parser, width_of(width)?)?;
                self.push(place, text)?;
                Ok(None)
            }
            SizedKind::NatLess | SizedKind::NatLessEqual => {
                let bound = if kind == SizedKind::NatLess {
                    width.saturating_sub(1)
                } else {
                    width
                };
                let value = read_u64(parser, bits_for(bound)?)?;
                if value > bound {
                    return Err(failure(
                        TonConnectSignDataCellFailure::ConstraintViolated,
                        format!("{value} is above the bound {bound}"),
                    ));
                }
                self.push(place, value.to_string())?;
                Ok(Some(value))
            }
        }
    }

    fn decode_builtin(
        &mut self,
        parser: &mut CellParser<'_>,
        type_name: &str,
        args: &'s [Arg],
        env: &Env<'s>,
        place: Place<'_>,
    ) -> Outcome<Option<u64>> {
        match (type_name, args) {
            ("Bool", []) => {
                let value = if read_u64(parser, 1)? == 1 {
                    "true"
                } else {
                    "false"
                };
                self.push(place, value.to_owned())?;
                Ok(None)
            }
            ("Maybe", [Arg::Type(inner)]) => {
                if read_u64(parser, 1)? == 1 {
                    let _ = self.decode_type(parser, inner, env, place.deeper())?;
                } else {
                    self.push(place, "none".to_owned())?;
                }
                Ok(None)
            }
            ("Either", [Arg::Type(left), Arg::Type(right)]) => {
                let inner = if read_u64(parser, 1)? == 1 {
                    right
                } else {
                    left
                };
                let _ = self.decode_type(parser, inner, env, place.deeper())?;
                Ok(None)
            }
            ("Both", [Arg::Type(first), Arg::Type(second)]) => {
                self.push(place, "pair".to_owned())?;
                let _ = self.decode_type(parser, first, env, place.child("first"))?;
                let _ = self.decode_type(parser, second, env, place.child("second"))?;
                Ok(None)
            }
            ("VarUInteger", [Arg::Nat(bytes)]) => {
                self.decode_var_integer(parser, env.eval(bytes)?, false, place)
            }
            ("VarInteger", [Arg::Nat(bytes)]) => {
                self.decode_var_integer(parser, env.eval(bytes)?, true, place)
            }
            ("Coins" | "Grams", []) => self.decode_var_integer(parser, 16, false, place),
            ("MsgAddress", []) => self.decode_address(parser, AddressKinds::Any, place),
            ("MsgAddressInt", []) => self.decode_address(parser, AddressKinds::Internal, place),
            ("MsgAddressExt", []) => self.decode_address(parser, AddressKinds::External, place),
            ("Cell" | "Any", []) => {
                let rest = parser
                    .read_remaining()
                    .map_err(|_| truncated("cell ends early"))?;
                self.check_cell_value(&rest, place.name.len())?;
                let bytes = BoC::new(rest)
                    .to_bytes(false)
                    .map_err(|_| invalid_cell("cell cannot be serialized"))?;
                let length = bytes
                    .len()
                    .checked_mul(2)
                    .and_then(|length| length.checked_add(place.name.len()))
                    .ok_or_else(|| limit("result is longer than 32768 bytes"))?;
                self.ensure_room(length)?;
                self.push(place, hex(&bytes))?;
                Ok(None)
            }
            _ => Err(unsupported(format!(
                "unsupported type {:?}",
                echo(type_name)
            ))),
        }
    }

    /// Bounds a `Cell`/`Any` value before it is serialized.
    ///
    /// `BoC` serialization is quadratic in the cell count for some DAG shapes,
    /// so this linear walk over the distinct cells (by their memoized hashes)
    /// charges one step per cell and refuses the value once it has more than
    /// `MAX_CELL_VALUE_CELLS` cells or its estimated hex no longer fits the
    /// output. The estimate is 2 descriptor bytes, the data bytes and 4 bytes
    /// per reference for every distinct cell.
    fn check_cell_value(&mut self, value: &TonCell, name_bytes: usize) -> Outcome<()> {
        let mut seen = HashSet::new();
        let mut pending = vec![value];
        let mut bytes = 0_usize;
        while let Some(cell) = pending.pop() {
            let hash = cell
                .hash()
                .map_err(|_| invalid_cell("cell cannot be hashed"))?;
            if !seen.insert(hash) {
                continue;
            }
            self.step()?;
            if seen.len() > MAX_CELL_VALUE_CELLS {
                return Err(limit("cell value has more than 256 cells"));
            }
            let refs = cell.refs();
            bytes = refs
                .len()
                .checked_mul(4)
                .and_then(|refs| refs.checked_add(2))
                .and_then(|size| size.checked_add(cell.data_len_bits().div_ceil(8)))
                .and_then(|size| size.checked_add(bytes))
                .ok_or_else(|| limit("result is longer than 32768 bytes"))?;
            let length = bytes
                .checked_mul(2)
                .and_then(|length| length.checked_add(name_bytes))
                .ok_or_else(|| limit("result is longer than 32768 bytes"))?;
            self.ensure_room(length)?;
            pending.extend(refs);
        }
        Ok(())
    }

    /// `VarUInteger n` / `VarInteger n`: a `#< n` byte length, then that many bytes.
    fn decode_var_integer(
        &mut self,
        parser: &mut CellParser<'_>,
        bytes: u64,
        signed: bool,
        place: Place<'_>,
    ) -> Outcome<Option<u64>> {
        if !(1..=MAX_VAR_INTEGER_BYTES).contains(&bytes) {
            return Err(unsupported(format!(
                "unsupported variable integer size {bytes}"
            )));
        }
        let length = read_u64(parser, bits_for(bytes.saturating_sub(1))?)?;
        let width = length
            .checked_mul(8)
            .ok_or_else(|| unsupported("arithmetic overflow"))?;
        let width = width_of(width)?;
        if signed {
            let text = if width == 0 {
                "0".to_owned()
            } else {
                read_int(parser, width)?
            };
            self.push(place, text)?;
            Ok(None)
        } else {
            let (text, value) = read_uint(parser, width)?;
            self.push(place, text)?;
            Ok(value)
        }
    }

    fn decode_address(
        &mut self,
        parser: &mut CellParser<'_>,
        kinds: AddressKinds,
        place: Place<'_>,
    ) -> Outcome<Option<u64>> {
        let external = matches!(kinds, AddressKinds::Any | AddressKinds::External);
        let internal = matches!(kinds, AddressKinds::Any | AddressKinds::Internal);
        let text = match read_u64(parser, 2)? {
            0b00 if external => "addr_none".to_owned(),
            0b01 if external => {
                let length = read_u64(parser, 9)?;
                let bits = read_bit_string(parser, width_of(length)?)?;
                format!("addr_extern:{bits}")
            }
            0b10 if internal => {
                if read_u64(parser, 1)? == 1 {
                    return Err(unsupported("anycast addresses"));
                }
                let workchain = read_u64(parser, 8)?;
                let workchain = u8::try_from(workchain)
                    .map(|byte| i8::from_be_bytes([byte]))
                    .map_err(|_| invalid_cell("workchain does not fit 8 bits"))?;
                require_bits(parser, 256)?;
                let hash = parser
                    .read_bits(256)
                    .map_err(|_| truncated("cell ends early"))?;
                let hash = <[u8; 32]>::try_from(hash.as_slice())
                    .map_err(|_| truncated("cell ends early"))?;
                FriendlyAddress::from_raw(
                    RawAccountAddress::new(i32::from(workchain), hash),
                    false,
                    self.testnet,
                )
                .map_or_else(
                    |_| format!("{workchain}:{}", hex(&hash)),
                    |address| address.as_str().to_owned(),
                )
            }
            0b11 if internal => return Err(unsupported("addr_var addresses")),
            _ => {
                return Err(failure(
                    TonConnectSignDataCellFailure::TagMismatch,
                    "address kind does not match its type",
                ));
            }
        };
        self.push(place, text)?;
        Ok(None)
    }
}

fn condition_holds(condition: &Condition, env: &Env<'_>) -> Outcome<bool> {
    let flag = env
        .nat(&condition.flag)
        .ok_or_else(|| unsupported(format!("{:?} is not a bound number", echo(&condition.flag))))?;
    Ok(match condition.bit {
        None => flag != 0,
        Some(bit) => flag.checked_shr(bit).unwrap_or(0) & 1 == 1,
    })
}

fn constraint_holds(constraint: &Constraint, env: &Env<'_>) -> Outcome<bool> {
    let left = env.eval(&constraint.left)?;
    let right = env.eval(&constraint.right)?;
    Ok(match constraint.relation {
        Relation::Equal => left == right,
        Relation::Less => left < right,
        Relation::LessEqual => left <= right,
        Relation::Greater => left > right,
        Relation::GreaterEqual => left >= right,
    })
}

/// A runtime width as `usize`; a width no cell can hold reads as truncation.
fn width_of(width: u64) -> Outcome<usize> {
    usize::try_from(width).map_err(|_| truncated("cell ends early"))
}

/// Bits needed to write every value up to `value`.
fn bits_for(value: u64) -> Outcome<usize> {
    let bits = u64::BITS.saturating_sub(value.leading_zeros());
    usize::try_from(bits).map_err(|_| unsupported("unsupported width"))
}

fn bits_left(parser: &mut CellParser<'_>) -> Outcome<usize> {
    parser
        .data_bits_left()
        .map_err(|_| invalid_cell("cell cannot be read"))
}

/// Fails with `TruncatedCell` unless `width` bits remain; every read calls it first.
fn require_bits(parser: &mut CellParser<'_>, width: usize) -> Outcome<()> {
    let left = bits_left(parser)?;
    if width > left {
        return Err(truncated(format!(
            "cell ends early: {width} bits needed, {left} left"
        )));
    }
    Ok(())
}

/// Reads at most 64 bits as an unsigned number.
fn read_u64(parser: &mut CellParser<'_>, width: usize) -> Outcome<u64> {
    if width > 64 {
        return Err(unsupported("unsupported width"));
    }
    require_bits(parser, width)?;
    parser
        .read_num::<u64>(width)
        .map_err(|_| truncated("cell ends early"))
}

/// Reads an unsigned number of up to 256 bits as decimal, with its value when it fits `u64`.
fn read_uint(parser: &mut CellParser<'_>, width: usize) -> Outcome<(String, Option<u64>)> {
    if width <= 64 {
        let value = read_u64(parser, width)?;
        return Ok((value.to_string(), Some(value)));
    }
    require_bits(parser, width)?;
    let value = parser
        .read_num::<BigUint>(width)
        .map_err(|_| truncated("cell ends early"))?;
    Ok((value.to_string(), u64::try_from(&value).ok()))
}

/// Reads a two's-complement number of 1 to 257 bits as decimal.
fn read_int(parser: &mut CellParser<'_>, width: usize) -> Outcome<String> {
    require_bits(parser, width)?;
    let value = parser
        .read_num::<BigInt>(width)
        .map_err(|_| truncated("cell ends early"))?;
    Ok(value.to_string())
}

fn read_bit_string(parser: &mut CellParser<'_>, width: usize) -> Outcome<String> {
    require_bits(parser, width)?;
    let bytes = parser
        .read_bits(width)
        .map_err(|_| truncated("cell ends early"))?;
    Ok(hex_bits(&bytes, width))
}

/// The next reference, refused when missing or exotic.
fn next_ref(parser: &mut CellParser<'_>) -> Outcome<TonCell> {
    if parser.refs_left() == 0 {
        return Err(truncated("cell ends before a reference"));
    }
    let child = parser
        .read_next_ref()
        .map_err(|_| truncated("cell ends before a reference"))?
        .clone();
    if child.cell_type().is_exotic() {
        return Err(invalid_cell("exotic cells are not decodable"));
    }
    Ok(child)
}

fn ensure_empty(parser: &mut CellParser<'_>) -> Outcome<()> {
    let bits = bits_left(parser)?;
    let refs = parser.refs_left();
    if bits == 0 && refs == 0 {
        return Ok(());
    }
    Err(failure(
        TonConnectSignDataCellFailure::TrailingData,
        format!("{bits} bits and {refs} refs left"),
    ))
}

fn hex_digit(nibble: u8) -> char {
    char::from_digit(u32::from(nibble), 16).unwrap_or('0')
}

/// Lowercase hex of whole bytes.
fn hex(bytes: &[u8]) -> String {
    let mut text = String::with_capacity(bytes.len().saturating_mul(2));
    for byte in bytes {
        text.push(hex_digit(byte.wrapping_shr(4)));
        text.push(hex_digit(byte & 0x0f));
    }
    text
}

/// Hex of the first `len` bits of `bytes` (zero-padded as `read_bits` returns them).
///
/// A length that is not a multiple of 4 uses the Fift form: the last nibble
/// carries a completion `1` bit after the data bits, followed by `_`.
fn hex_bits(bytes: &[u8], len: usize) -> String {
    let mut nibbles = bytes
        .iter()
        .flat_map(|byte| [byte.wrapping_shr(4), byte & 0x0f])
        .collect::<Vec<_>>();
    nibbles.truncate(len.div_ceil(4));
    let completion = match len & 3 {
        1 => 0b0100,
        2 => 0b0010,
        3 => 0b0001,
        _ => 0,
    };
    if completion != 0
        && let Some(last) = nibbles.last_mut()
    {
        *last |= completion;
    }
    let mut text = nibbles.into_iter().map(hex_digit).collect::<String>();
    if completion != 0 {
        text.push('_');
    }
    text
}
