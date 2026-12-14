package com.acme.shop

import io.micronaut.runtime.Micronaut

/** 应用入口：Micronaut 5 的 Micronaut 类只有 run()，没有 main()。 */
class Application {
    static void main(String[] args) {
        Micronaut.run(Application, args)
    }
}
