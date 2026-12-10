(ns fixture.core (:require [vis :as vis]))
(vis/defasync- greet [name] (str "Hello, " name "!"))
