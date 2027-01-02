;; The MIT License (MIT)
;;
;; Copyright (c) 2016 Richard Hull
;;
;; Permission is hereby granted, free of charge, to any person obtaining a copy
;; of this software and associated documentation files (the "Software"), to deal
;; in the Software without restriction, including without limitation the rights
;; to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
;; copies of the Software, and to permit persons to whom the Software is
;; furnished to do so, subject to the following conditions:
;;
;; The above copyright notice and this permission notice shall be included in all
;; copies or substantial portions of the Software.
;;
;; THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
;; IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
;; FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
;; AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
;; LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
;; OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
;; SOFTWARE.

(ns infix.grammar
  (:refer-clojure :exclude [boolean])
  (:require
   [jasentaa.monad :as m]
   [jasentaa.position :refer [strip-location]]
   [jasentaa.parser.basic :refer :all]
   [jasentaa.parser.combinators :refer :all]
   [infix.core :refer [operator-precedence right-associative-operators operator-alias]]))

(def ^:private operator-aliases @operator-alias)

; expression ::= operand { operator operand }.
; operand ::= "(" expression ")" | boolean | number | var | function | ternary.
; operator ::= ">>>" | ">>" | "<<" | ">=" | "<=" | "==" | "!=" | "||" | "&&" | "**"
;            | ">" | "<" | "=" | "+" | "-" | "*" | "/" | "÷" | "%" | "|" | "&" | ".".
; Operators are tried longest first. Their order is taken from
; infix.core/operator-precedence, the same order the infix macro uses.
;
; function ::= envref expression | envref "(" <empty> | expression { "," expression } ")".
; ternary ::= "(" expression ")" "?" expression ":" expression.
; envref ::= letter | "_" { letter | digit | "_"  | "." }.
; var ::= envref.
; boolean :: = "true" | "false"
; number ::= integer | decimal | rational | binary | hex
; binary :: = [ "-" ] "0b" { "0" | "1" }.
; hex :: = [ "-" ] "0x" | "#" { "0" | ... | "9" | "A" | ... | "F" | "a" | ... | "f" }.
; integer :: = [ "-" ] digits.
; decimal :: = [ "-" ] digits "." digits.
; rational :: = integer "/" digits.
; letter ::= any Unicode letter.
; digit ::= "0" | "1" | ... | "8" | "9".
; digits ::= digit { digit }.

(def digit (from-re #"[0-9]"))

(def letter
  (any-of
   (from-re #"\p{L}")
   ;; Jasentaa reads a UTF-16 code unit at a time, so letters like 𝑥 need two.
   (m/do*
    (high <- (sat #(Character/isHighSurrogate %)))
    (low <- (sat #(Character/isLowSurrogate %)))
    (if (Character/isLetter (Character/toCodePoint (:char high) (:char low)))
      (m/return (list high low))
      m/failure))))

(def alpha-num (any-of letter digit (match "_") (match ".")))

(def digits
  (m/do*
   (text <- (plus digit))
   (m/return (strip-location text))))

(def identifier
  (m/do*
   (fst <- (any-of letter (match "_") (match ".")))
   (rst <- (many alpha-num))
   (m/return (let [kw (keyword (strip-location (cons fst rst)))]
               (fn [env]
                 (if (contains? env kw)
                   (get env kw)
                   (throw (IllegalStateException.
                           (str (name kw) " is not bound in environment")))))))))

(def envref (token identifier))

(def var envref)

(def binary
  (m/do*
   (sign <- (optional (match "-")))
   (string "0b")
   (value <- (m/do*
              (text <- (token (plus (from-re #"[01]"))))
              (m/return (strip-location text))))
   (m/return (constantly (Long/parseLong (str (strip-location sign) value) 2)))))

(def hex
  (m/do*
   (sign <- (optional (match "-")))
   (any-of
    (match "#")
    (string "0x"))
   (value <- (m/do*
              (text <- (token (plus (from-re #"[0-9A-Fa-f]"))))
              (m/return (strip-location text))))
   (m/return (constantly (Long/parseLong (str (strip-location sign) value) 16)))))

(def integer
  (m/do*
   (sign <- (optional (match "-")))
   (value <- (token digits))
   (m/return (constantly (Long/parseLong (str (strip-location sign) value))))))

(def rational
  (m/do*
   (dividend <- integer)
   (match "/")
   (divisor <- (token digits))
   (m/return (constantly (/ (dividend) (Long/parseLong divisor))))))

(def decimal
  (m/do*
   (sign <- (optional (match "-")))
   (i <- digits)
   (p <- (match "."))
   (d <- (token digits))
   (m/return (constantly (Double/parseDouble (str (strip-location sign) i "." d))))))

(def number
  (any-of integer decimal rational binary hex))

(def boolean
  (m/do*
   (value <- (token (any-of (string "true") (string "false"))))
   (m/return (constantly (Boolean/parseBoolean (str (strip-location value)))))))

(defn list-of [parser]
  (optional (separated-by (token parser) (symb ","))))

(declare expression)

(def function
  (or-else
   (m/do*
    (f <- identifier)
    (plus (match " "))
    (expr <- expression)
    (m/return (fn [env]
                ((f env) (expr env)))))
   (m/do*
    (f <- envref)
    (symb "(")
    (args <- (list-of expression))
    (symb ")")
    (m/return (fn [env]
                (apply
                 (f env)
                 (map #(% env) args)))))))

(def ternary-op
  (m/do*
   (symb "(")
   (condition <- expression)
   (symb ")")
   (symb "?")
   (yes-exp <- expression)
   (symb ":")
   (no-exp <- expression)
   (m/return (fn [env]
               (if (condition env) (yes-exp env) (no-exp env))))))

(def base
  (any-of
   (m/do*
    (symb "(")
    (e <- expression)
    (symb ")")
    (m/return e))
   boolean
   number
   var
   function
   ternary-op))

(defn- not-followed-by [parser]
  (fn [input]
    (if (empty? (parser input))
      (list [nil input])
      '())))

(def dot-op
  (m/do*
   (text <- (string "."))
   (not-followed-by digit)
   (m/return text)))

(defn- op-text [op]
  (if (string? op)
    (string op)
    op))

(def operator
  (m/do*
   (op <- (reduce choice
                  (map op-text
                       [">>>"
                        ">>" "<<" ">=" "<=" "==" "!=" "||" "&&" "**"
                        ">" "<" "=" "+" "-" "*" "/" "÷" "%" "|" "&" dot-op])))
   (m/return (symbol (str (strip-location op))))))

(defn- resolve-var [arg env]
  (let [v (arg env)]
    (if (var? v)
      (var-get v)
      v)))

(defn- resolve-operator [op env]
  (let [kw (keyword (str op))]
    (if (contains? env kw)
      (get env kw)
      (throw (IllegalStateException.
              (str (name kw) " is not bound in environment"))))))

(defn- binary-expression [op left right]
  (fn [env]
    ((resolve-operator op env)
     (resolve-var left env)
     (resolve-var right env))))

(defn- order-expression
  "Order a flat infix list exactly as infix.core/rewrite does."
  [items names]
  (if (= (count items) 1)
    (fn [env]
      (resolve-var (first items) env))
    (loop [ops operator-precedence]
      (if-let [op (first ops)]
        (let [idx (if (right-associative-operators op)
                    (.indexOf ^java.util.List names op)
                    (.lastIndexOf ^java.util.List names op))]
          (if (pos? idx)
            (binary-expression (nth items idx)
                               (order-expression (subvec items 0 idx)
                                                 (subvec names 0 idx))
                               (order-expression (subvec items (inc idx))
                                                 (subvec names (inc idx))))
            (recur (next ops))))
        (throw (IllegalStateException. "No operator in expression"))))))

(def expression
  (m/do*
   (first-operand <- base)
   (rst <- (many
            (m/do*
             spaces
             (op <- (token operator))
             (operand <- base)
             (m/return [op operand]))))
   (m/return
    (let [items (vec (cons first-operand (mapcat identity rst)))
          names (mapv #(get operator-aliases % %) items)]
      (order-expression items names)))))
