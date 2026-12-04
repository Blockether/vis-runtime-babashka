(ns legacy-blake2b
  "BLAKE2b-128 for checkpoint digests written by old hosts."
  (:import [java.nio ByteBuffer ByteOrder]))

;; BLAKE2b initialization and message permutations (RFC 7693).
(def ^:private iv
  [0x6a09e667f3bcc908 -4942790177534073029 0x3c6ef372fe94f82b -6534734903238641935
   0x510e527fade682d1 -7276294671716946913 0x1f83d9abfb41bd6b 0x5be0cd19137e2179])

(def ^:private sigma
  [[0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15]
   [14 10 4 8 9 15 13 6 1 12 0 2 11 7 5 3]
   [11 8 12 0 5 2 15 13 10 14 3 6 7 1 9 4]
   [7 9 3 1 13 12 11 14 2 6 5 10 4 0 15 8]
   [9 0 5 7 2 4 10 15 14 1 11 12 6 8 3 13]
   [2 12 6 10 0 11 8 3 4 13 7 5 15 14 1 9]
   [12 5 1 15 14 13 4 10 0 7 6 3 9 2 8 11]
   [13 11 7 14 12 1 3 9 5 0 15 4 8 6 2 10]
   [6 15 14 9 11 3 0 8 12 2 13 7 1 4 10 5]
   [10 2 8 4 7 6 1 5 15 11 9 14 3 12 13 0]])

(defmacro ^:private round! [v m s]
  (let [registers (mapv #(symbol (str "r" %)) (range 16))
        load (mapcat (fn [i r] [r `(aget ~v ~i)]) (range) registers)
        store (map (fn [i r] `(aset-long ~v ~i ~r)) (range) registers)
        mix (fn [^long i [a b c d]]
              (let [[a b c d] (map registers [a b c d])]
                [a `(unchecked-add (unchecked-add ~a ~b) (aget ~m (nth ~s ~(* 2 i))))
                 d `(Long/rotateRight (bit-xor ~d ~a) 32)
                 c `(unchecked-add ~c ~d)
                 b `(Long/rotateRight (bit-xor ~b ~c) 24)
                 a `(unchecked-add (unchecked-add ~a ~b) (aget ~m (nth ~s ~(inc (* 2 i)))))
                 d `(Long/rotateRight (bit-xor ~d ~a) 16)
                 c `(unchecked-add ~c ~d)
                 b `(Long/rotateRight (bit-xor ~b ~c) 63)]))
        columns [[0 4 8 12] [1 5 9 13] [2 6 10 14] [3 7 11 15]]
        diagonals [[0 5 10 15] [1 6 11 12] [2 7 8 13] [3 4 9 14]]]
    `(let [~@load ~@(mapcat mix (range) (concat columns diagonals))] ~@store)))

(defn- compress! [^longs h ^longs v ^longs m end last?]
  (System/arraycopy h 0 v 0 8)
  (dotimes [i 8] (aset-long v (+ i 8) (long (nth iv i))))
  ;; Checkpoints fit in one 64-bit byte counter.
  (aset-long v 12 (bit-xor (aget v 12) (long end)))
  (when last? (aset-long v 14 (bit-not (aget v 14))))
  (dotimes [round 12]
    (let [s (nth sigma (rem round 10))]
      (round! v m s)))
  (dotimes [i 8] (aset-long h i (bit-xor (aget h i) (aget v i) (aget v (+ i 8))))))

(defn digest ^bytes [^bytes raw]
  (let [h (long-array iv)
        v (long-array 16)
        m (long-array 16)
        in (doto (ByteBuffer/wrap raw) (.order ByteOrder/LITTLE_ENDIAN))
        n (alength raw)]
    ;; Fanout 1, depth 1, no key, 16 output bytes.
    (aset-long h 0 (bit-xor (aget h 0) 0x01010010))
    (loop []
      (if (> (.remaining in) 128)
        (do (dotimes [i 16] (aset-long m i (.getLong in)))
            (compress! h v m (.position in) false)
            (recur))
        (let [last-block (doto (ByteBuffer/allocate 128) (.order ByteOrder/LITTLE_ENDIAN))]
          (.put last-block in)
          (.rewind last-block)
          (dotimes [i 16] (aset-long m i (.getLong last-block)))
          (compress! h v m n true))))
    (.array (doto (ByteBuffer/allocate 16)
              (.order ByteOrder/LITTLE_ENDIAN)
              (.putLong (aget h 0))
              (.putLong (aget h 1))))))
